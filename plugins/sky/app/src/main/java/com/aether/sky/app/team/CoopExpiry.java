package com.aether.sky.app.team;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.i18n.SkyFeedback;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.repository.IslandRepository;
import com.aether.sky.domain.CoopExpirations.Grant;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Schedules warnings and revokes co-op grants on timeout or logout. */
public final class CoopExpiry {
    private final AetherPlugin plugin;
    private final SkyService sky;
    private final SessionRegistry sessions;
    private final SkyFeedback feedback;
    private final Supplier<IslandRepository> repository;

    public CoopExpiry(AetherPlugin plugin, SkyService sky, SkyFeedback feedback, Supplier<IslandRepository> repository) {
        this.plugin = plugin;
        this.sky = sky;
        sessions = plugin.get(SessionRegistry.class);
        this.feedback = feedback;
        this.repository = repository;
    }

    public void install(ResourceScope scope) {
        sessions.addListener(new SessionListener() {
            @Override
            public void onQuit(AetherSession session) {
                if (sky.ready()) repository.get().expires.logout(session.playerId()).forEach(g -> revoke(g, 0));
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
            String renewArgs = grant.player() + " 30m " + current.logout() + " " + current.template();
            Component message = sky.message("expiring", feedback.displayName(grant.player()))
                    .append(feedback.link(sky.message("renew"), "coop", renewArgs));
            Player target = sessions.onlinePlayer(grant.player());
            if (target != null) message = message.append(feedback.link(sky.message("permanent"), "invite", target.getName()));
            owner.sendMessage(message);
        }
        for (Grant grant : repo.expires.due(now)) revoke(grant, 0);
    }

    private void revoke(Grant grant, int attempt) {
        if (sky.island(grant.island()) == null) return;
        var repo = repository.get();
        repo.withIslandLock(grant.island(), () -> repo.load(grant.island()).thenCompose(data -> {
            var current = data.coops().get(grant.player());
            if (current == null || current.expires() != grant.expiresAt()) {
                return CompletableFuture.completedFuture(false);
            }
            IslandData next = data.copy();
            next.coops().remove(grant.player());
            return repo.save(data, next, null, Kind.TEAM).thenApply(saved -> {
                sky.notifyPlayer(grant.player(), "expired", saved.name());
                return true;
            });
        })).whenComplete((removed, error) -> {
            if (error == null) return;
            if (attempt >= 5) {
                plugin.getSLF4JLogger().error("Failed to revoke expired coop {} after {} retries", grant, attempt, error);
                return;
            }
            plugin.scheduler().runAsyncDelayed(1000L << Math.min(attempt, 4), () -> revoke(grant, attempt + 1));
        });
    }
}
