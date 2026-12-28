package com.aether.sky.app.player;

import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.common.BatchedPlayerNotifier;
import com.aether.gameplay.player.PlayerDataCodec;
import com.aether.gameplay.player.PlayerDataStore;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.storage.SkySchema;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.serializer.json.JSONComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Loads and persists player state through the shared player data store with UPSERT batching. */
public final class SkyPlayers {
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    public final PlayerDataStore<SkyPlayerData> store;
    private final AetherPlugin plugin;
    private final SessionRegistry sessions;
    private final SkySchema t;
    private static final JSONComponentSerializer JSON = JSONComponentSerializer.json();
    private final BatchedPlayerNotifier<Component> messages;

    public SkyPlayers(AetherPlugin plugin, SkySchema tables, ResourceScope scope, java.util.function.Supplier<String> border) {
        this.plugin = plugin;
        t = tables;
        store = scope.own(new PlayerDataStore<>(new Codec(tables, border), plugin.io(BackgroundIoExecutor.IoDomain.DATABASE),
                PlayerDataStore.Options.DEFAULT, ex -> plugin.getSLF4JLogger().error("Sky player data", ex)));
        sessions = plugin.get(SessionRegistry.class);
        scope.own(store.registerEvents(plugin));
        store.attachSessions(sessions, scope);
        scope.own(store.enableAutoFlush(plugin.scheduler(), 3000));
        messages = scope.own(new BatchedPlayerNotifier<>(
                (a, b) -> a.append(Component.newline()).append(b),
                message -> message,
                this::deliver
        ));
        messages.bindSessions(sessions, scope, true);
        messages.start(plugin.scheduler()::runAsyncDelayed, 1500);
    }

    public SkyPlayerData current(Player player) {
        var data = store.getOnline(player.getUniqueId());
        if (data == null) throw new SkyProblem("errors.loading");
        return data;
    }

    public void preferences(Player player, UnaryOperator<SkyPlayerData.Preferences> change) {
        store.mutateLoaded(player.getUniqueId(), old -> old.preferences(change.apply(old.prefs())));
    }

    public void notify(UUID id, Component message) {
        if (store.getOnline(id) != null) messages.record(id, message);
        else deliver(id, message);
    }

    private @Nullable Player online(UUID id) {
        return store.getOnline(id) == null ? null : sessions.onlinePlayer(id);
    }

    private void deliver(UUID id, Component message) {
        Player player = online(id);
        if (player != null) {
            player.sendMessage(message);
            return;
        }
        // A cold load can overlap join. Choose the destination under the store lock, send outside it.
        var joined = new AtomicReference<Player>();
        String fallback = cachedName(id);
        store.mutateAsync(id, fallback == null ? "" : fallback, data -> {
            Player current = online(id);
            if (current == null) return data.notify(message);
            joined.set(current);
            return data;
        }).thenAccept(data -> {
            Player current = joined.get();
            if (current != null) current.sendMessage(message);
        }).exceptionally(ex -> {
            plugin.getSLF4JLogger().warn("Failed to deliver Sky notification for {}", id, ex);
            return null;
        });
    }

    public void finishJoin(Player player) {
        var pending = new ArrayList<Component>();
        String name = player.getName();
        store.mutateLoaded(player.getUniqueId(), old -> {
            pending.addAll(old.pending());
            return old.entered(name);
        });
        if (!pending.isEmpty()) player.sendMessage(Component.join(JoinConfiguration.newlines(), pending));
    }

    public static @Nullable UUID parseId(String input) {
        return input.length() == 36 && UUID_TEXT.matcher(input).matches() ? UUID.fromString(input) : null;
    }

    public CompletableFuture<UUID> resolveId(String input) {
        UUID parsed = parseId(input);
        if (parsed != null) return CompletableFuture.completedFuture(parsed);
        return byName(input).thenApply(id -> {
            if (id == null) throw new SkyProblem("errors.player", input);
            return id;
        });
    }

    public CompletableFuture<@Nullable UUID> byName(String name) {
        if (name.isBlank()) return CompletableFuture.completedFuture(null);
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return CompletableFuture.completedFuture(online.getUniqueId());
        return t.db.readAsync(s -> resolveOffline(s, t, name));
    }

    static @Nullable UUID resolveOffline(SqlSession s, SkySchema schema, String name) {
        var ids = s.queryList("SELECT player_uuid FROM " + schema.players + " WHERE last_name_lower=? LIMIT 2",
                p -> p.setString(1, name.toLowerCase(Locale.ROOT)), row -> UUID.fromString(row.getString(1)));
        if (ids.size() > 1) throw new SkyProblem("errors.ambiguous-player", name);
        return ids.isEmpty() ? null : ids.getFirst();
    }

    public @Nullable String cachedName(UUID id) {
        Player online = sessions.onlinePlayer(id);
        if (online != null) return online.getName();
        var data = store.getCached(id);
        return data != null && !data.name().isEmpty() ? data.name() : null;
    }

    public CompletableFuture<@Nullable String> resolveName(UUID id) {
        String cached = cachedName(id);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return store.loadAsync(id, "").thenApply(data -> data.name().isBlank() ? null : data.name());
    }

    /** One indexed join for a profile; avoids loading player preferences and notifications for map labels. */
    public static CompletableFuture<Map<UUID, String>> islandOwnerNames(SkySchema t, String mode) {
        return t.db.readAsync(s -> {
            Map<UUID, String> names = new HashMap<>();
            s.forEachRow("SELECT i.owner_uuid,p.last_name FROM " + t.islands + " i JOIN " + t.players
                            + " p ON p.player_uuid=i.owner_uuid WHERE i.game_mode=? AND i.status='ACTIVE' AND p.last_name<>''",
                    p -> p.setString(1, mode), row -> names.put(UUID.fromString(row.getString(1)), row.getString(2)));
            return names;
        });
    }

    public CompletableFuture<Integer> stat(UUID id, String key) {
        return t.db.readAsync(s -> {
            Integer v = s.queryOne("SELECT stat_value FROM " + t.stats + " WHERE player_uuid=? AND stat_key=?",
                    p -> p.setString(1, id.toString()).setString(2, key), r -> r.getInt(1));
            return v == null ? 0 : v;
        });
    }

    public CompletableFuture<Integer> incrementStat(UUID id, String key, int delta) {
        String upsert = t.upsertStat();
        return t.db.writeAsync(s -> {
            s.update(upsert, p -> p.setString(1, id.toString()).setString(2, key).setInt(3, delta));
            Integer v = s.queryOne("SELECT stat_value FROM " + t.stats + " WHERE player_uuid=? AND stat_key=?",
                    p -> p.setString(1, id.toString()).setString(2, key), r -> r.getInt(1));
            return v == null ? 0 : v;
        });
    }

    public CompletableFuture<Void> clearStat(UUID id, String key) {
        return t.db.writeVoidAsync(s -> s.update("DELETE FROM " + t.stats + " WHERE player_uuid=? AND stat_key=?",
                p -> p.setString(1, id.toString()).setString(2, key)));
    }

    record Codec(SkySchema t, java.util.function.Supplier<String> border) implements PlayerDataCodec<SkyPlayerData> {
        @Override
        public @Nullable SkyPlayerData load(UUID id) {
            return t.db.read(s -> s.queryOne("SELECT " + SkySchema.PLAYER_COLUMNS.substring("player_uuid,".length())
                            + " FROM " + t.players + " WHERE player_uuid=?",
                    p -> p.setString(1, id.toString()), r -> new SkyPlayerData(r.getString(1),
                            new SkyPlayerData.Preferences(r.getString(3), r.getString(4), r.getInt(5) != 0),
                            new SkyPlayerData.Progress(r.getLong(6), r.getLong(7), r.getInt(8), r.getString(9)),
                            r.getString(10).lines().map(JSON::deserialize).toList(), r.getInt(11) != 0, r.getString(12))));
        }

        @Override
        public SkyPlayerData createDefault(UUID id, String name) {
            return new SkyPlayerData(name,
                    new SkyPlayerData.Preferences("smart", border.get(), false),
                    new SkyPlayerData.Progress(0, 0, 0, ""), List.of(), false, "");
        }

        @Override
        public void saveBatch(List<DirtyEntry<SkyPlayerData>> batch) {
            String upsert = t.upsertPlayer();
            t.db.writeTransactionVoid(s -> s.batch(upsert, batch, (p, entry) -> {
                SkyPlayerData d = entry.data();
                p.setString(1, entry.playerId().toString()).setString(2, d.name())
                        .setString(3, d.name().toLowerCase(Locale.ROOT))
                        .setString(4, d.prefs().mode()).setString(5, d.prefs().border())
                        .setInt(6, d.prefs().flight() ? 1 : 0).setLong(7, d.progress().createUntil())
                        .setLong(8, d.progress().resetUntil()).setInt(9, d.progress().resets())
                        .setString(10, d.progress().uses())
                        .setString(11, d.pending().stream().map(JSON::serialize).collect(Collectors.joining("\n")))
                        .setInt(12, d.clear() ? 1 : 0).setString(13, d.evict());
            }));
        }
    }
}
