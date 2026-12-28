package com.aether.sky.app.team;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.config.SkyConfig.CoopPolicy;
import com.aether.sky.app.i18n.SkyFeedback;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.repository.IslandRepository;
import com.aether.sky.domain.CoopExpirations.Grant;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/** Schedules warnings and revokes co-op grants on timeout or logout. */
public final class CoopExpiry {
    static final long OFFLINE = Long.MAX_VALUE;
    private final AetherPlugin plugin;
    private final SkyService sky;
    private final SessionRegistry sessions;
    private final SkyFeedback feedback;
    private SessionKey<Long> joined;
    private final Supplier<IslandRepository> repository;
    private final Supplier<CoopPolicy> defaults;

    public CoopExpiry(AetherPlugin plugin, SkyService sky, SkyFeedback feedback, Supplier<IslandRepository> repository, Supplier<CoopPolicy> defaults) {
        this.plugin = plugin;
        this.sky = sky;
        sessions = plugin.get(SessionRegistry.class);
        this.feedback = feedback;
        this.repository = repository;
        this.defaults = defaults;
    }

    public void install(ResourceScope scope) {
        joined = sessions.keys().register("aethersky:coop_joined", null, null, false, scope);
        sessions.addListener(new SessionListener() {
            @Override
            public void onJoin(AetherSession session, Player player) {
                session.set(joined, System.currentTimeMillis());
            }

            @Override
            public void onQuit(AetherSession session) {
                if (sky.ready()) logout(session.playerId());
            }
        }, scope);
    }

    public void expire() {
        var repo = repository.get();
        long now = System.currentTimeMillis();
        for (Grant grant : repo.expires.expiring(now, 60_000)) {
            Island island = sky.island(grant.island());
            if (island == null) continue;
            Player owner = sessions.onlinePlayer(island.owner());
            IslandData data = repo.cached(island.id());
            if (owner == null || data == null) continue;
            IslandData.Coop current = data.coops().get(grant.player());
            if (current == null || current.expires() != grant.expiresAt()) continue;
            String renewArgs = grant.player() + " +30m";
            Component message = sky.message("expiring", feedback.displayName(grant.player()))
                    .append(feedback.link(sky.message("renew"), "coop", renewArgs));
            Player target = sessions.onlinePlayer(grant.player());
            if (target != null) message = message.append(feedback.link(sky.message("permanent"), "invite", target.getName()));
            owner.sendMessage(message);
        }
        repo.expires.due(now).forEach(this::revoke);
    }

    /** Recheck after publication in case a quit raced the database write or the last online member left. */
    public void reconcile(UUID island) {
        var entry = repository.get().directory.entry(island);
        if (entry == null || entry.frozen() || entry.access().collaborators().isEmpty()) return;
        var data = entry.hot();
        if (data == null) return;
        var expired = matching(data, stale(data, System.currentTimeMillis(), this::joinedAt));
        if (!expired.isEmpty()) revoke(island, (id, grant) -> grant.equals(expired.get(id)), 0);
    }

    static Map<UUID, IslandData.Coop> matching(IslandData data, BiPredicate<UUID, IslandData.Coop> stale) {
        var expired = new HashMap<UUID, IslandData.Coop>();
        data.coops().forEach((id, grant) -> {
            if (stale.test(id, grant)) expired.put(id, grant);
        });
        return expired;
    }

    public void prune(IslandData data) {
        if (data.coops().isEmpty()) return;
        var stale = stale(data, System.currentTimeMillis(), this::joinedAt);
        data.coops().entrySet().removeIf(e -> stale.test(e.getKey(), e.getValue()));
    }

    static BiPredicate<UUID, IslandData.Coop> stale(IslandData data, long now, ToLongFunction<UUID> joinedAt) {
        boolean ownerAway = joinedAt.applyAsLong(data.owner()) == OFFLINE;
        boolean allAway = ownerAway && data.members().keySet().stream().noneMatch(id -> joinedAt.applyAsLong(id) != OFFLINE);
        return (id, grant) -> grant.expires() <= now || grant.revoke(ownerAway, allAway)
                || grant.logout() && joinedAt.applyAsLong(id) > grant.grantedAt();
    }

    private long joinedAt(UUID player) {
        var session = sessions.find(player);
        if (session == null || session.onlinePlayer() == null) return OFFLINE;
        var start = session.get(joined);
        return start == null ? 0 : start;
    }

    private void logout(UUID leaving) {
        var repo = repository.get();
        repo.expires.logout(leaving).forEach(this::revoke);
        Island island = sky.member(leaving);
        if (island == null) return;
        var entry = repo.directory.entry(island.id());
        if (entry == null || entry.access().collaborators().isEmpty()) return;
        long cutoff = System.currentTimeMillis();
        boolean ownerAway = island.owner().equals(leaving) || sessions.onlinePlayer(island.owner()) == null;
        if (!ownerAway) return;
        boolean allAway = entry.access().members().stream()
                .noneMatch(id -> !id.equals(leaving) && sessions.onlinePlayer(id) != null);
        revoke(island.id(), (id, grant) -> grant.grantedAt() <= cutoff && grant.revoke(true, allAway), 0);
    }

    private void revoke(Grant grant) {
        revoke(grant.island(), (id, current) -> id.equals(grant.player())
                && current.grantedAt() == grant.grantedAt() && current.expires() == grant.expiresAt(), 0);
    }

    private void revoke(UUID island, BiPredicate<UUID, IslandData.Coop> condition, int attempt) {
        if (!sky.ready()) return;
        var repo = repository.get();
        var entry = repo.directory.entry(island);
        if (entry == null || entry.access().collaborators().isEmpty()) return;
        repo.withIslandLock(island, () -> repo.load(island).thenCompose(data -> {
            var revoked = matching(data, condition).keySet();
            if (revoked.isEmpty()) return CompletableFuture.completedFuture(null);
            IslandData next = data.copy();
            revoked.forEach(next.coops()::remove);
            return repo.save(data, next, null, Kind.TEAM).thenAccept(saved -> notifyRevoked(saved, revoked));
        })).whenComplete((removed, error) -> {
            if (error == null) return;
            if (!sky.ready() || repo != repository.get()) return;
            if (attempt == 5) plugin.getSLF4JLogger().error("Coop revocation delayed for {}, retrying once a minute", island, error);
            plugin.scheduler().runAsyncDelayed(retryDelay(attempt), () -> {
                if (sky.ready() && repository.get() == repo) revoke(island, condition, Math.min(6, attempt + 1));
            });
        });
    }

    private void notifyRevoked(IslandData saved, java.util.Set<UUID> revoked) {
        if (!defaults.get().resolve(saved.meta()).notifyOnExpire()) return;
        for (var id : revoked) {
            sky.notifyPlayer(id, "expired", saved.view().displayName());
            sky.notifyPlayer(saved.owner(), "coop-ended", feedback.displayName(id));
        }
    }

    static long retryDelay(int attempt) {
        return attempt < 5 ? 1000L << attempt : 60_000L;
    }
}
