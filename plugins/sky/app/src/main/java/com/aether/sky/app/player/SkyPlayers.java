package com.aether.sky.app.player;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.common.BatchedPlayerNotifier;
import com.aether.gameplay.player.PlayerDataCodec;
import com.aether.gameplay.player.PlayerDataStore;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.AetherSkyPlugin;
import com.aether.sky.app.storage.SkySchema;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Loads and persists player state through the shared player data store with UPSERT batching. */
public final class SkyPlayers {
    public final PlayerDataStore<SkyPlayerData> store;
    private final AetherSkyPlugin plugin;
    private final SkySchema t;
    private final Supplier<String> defaultLocale;
    private record Notice(String locale, Component text) {}
    private final BatchedPlayerNotifier<Notice> messages;

    public SkyPlayers(AetherSkyPlugin plugin, SkySchema tables, ResourceScope scope, Supplier<String> defaultLocale) {
        this.plugin = plugin;
        this.defaultLocale = defaultLocale;
        t = tables;
        store = scope.own(new PlayerDataStore<>(new Codec(), plugin.io(BackgroundIoExecutor.IoDomain.DATABASE),
                PlayerDataStore.Options.DEFAULT, ex -> plugin.getSLF4JLogger().error("Sky player data", ex)));
        SessionRegistry sessions = plugin.get(SessionRegistry.class);
        scope.own(store.registerEvents(plugin));
        scope.own(store.attachSessions(sessions, scope));
        scope.own(store.enableAutoFlush(plugin.scheduler(), 3000));
        messages = scope.own(new BatchedPlayerNotifier<>(
                (a, b) -> new Notice(b.locale, a.text.append(Component.newline()).append(b.text)),
                Notice::text,
                BatchedPlayerNotifier.chatDelivery()
        ));
        scope.own(messages.bindSessions(sessions, scope, false));
        messages.start(plugin.scheduler(), 1500);
    }

    public SkyPlayerData current(Player player) {
        var data = store.getOnline(player.getUniqueId());
        if (data == null) throw new SkyProblem("errors.loading");
        return data;
    }

    public void preferences(Player player, UnaryOperator<SkyPlayerData.Preferences> change) {
        store.mutateLoaded(player.getUniqueId(), old -> old.preferences(change.apply(old.prefs())));
    }

    public void notify(UUID id, Function<String, Component> richRender, Function<String, String> plainRender) {
        var current = store.getOnline(id);
        if (current != null) {
            String locale = current.prefs().language();
            messages.record(id, new Notice(locale, richRender.apply(locale)));
            return;
        }
        String fallback = cachedName(id);
        store.mutateAsync(id, fallback == null ? "" : fallback, data -> data.notify(plainRender.apply(data.prefs().language())))
                .exceptionally(ex -> {
                    plugin.getSLF4JLogger().warn("Failed to queue offline notification for {}", id, ex);
                    return null;
                });
    }

    public void joined(Player player) {
        UUID id = player.getUniqueId();
        SkyPlayerData data = current(player);
        if (!data.pending().isBlank()) {
            messages.record(id, new Notice(data.prefs().language(), Component.text(data.pending())));
        }
        store.mutateLoaded(id, old -> old.entered(player.getName()));
    }

    public CompletableFuture<Void> ensureJoined(Player player) {
        if (store.getOnline(player.getUniqueId()) != null) {
            joined(player);
            return CompletableFuture.completedFuture(null);
        }
        return store.attachAsync(player.getUniqueId(), player.getName())
                .thenAccept(loaded -> plugin.scheduler().runOnEntity(player, () -> {
                    if (store.getOnline(player.getUniqueId()) != null) joined(player);
                }, null));
    }

    public CompletableFuture<@Nullable UUID> byName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return t.db.readAsync(s -> s.queryOne("SELECT player_uuid FROM " + t.players + " WHERE last_name_lower=?",
                p -> p.setString(1, lower), row -> UUID.fromString(row.getString(1))));
    }

    public @Nullable String cachedName(UUID id) {
        var data = store.getCached(id);
        return data != null && !data.name().isEmpty() ? data.name() : null;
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

    private final class Codec implements PlayerDataCodec<SkyPlayerData> {
        @Override
        public @Nullable SkyPlayerData load(UUID id) {
            return t.db.read(s -> s.queryOne("SELECT " + SkySchema.PLAYER_COLUMNS.substring("player_uuid,".length())
                            + " FROM " + t.players + " WHERE player_uuid=?",
                    p -> p.setString(1, id.toString()), r -> new SkyPlayerData(r.getString(1),
                            new SkyPlayerData.Preferences(r.getString(3), r.getString(4), r.getString(5), r.getInt(6) != 0),
                            new SkyPlayerData.Progress(r.getLong(7), r.getLong(8), r.getInt(9), r.getString(10)),
                            r.getString(11), r.getInt(12) != 0, r.getString(13))));
        }

        @Override
        public SkyPlayerData createDefault(UUID id, String name) {
            return new SkyPlayerData(name == null ? "" : name,
                    new SkyPlayerData.Preferences(defaultLocale.get(), "smart", "blue", false),
                    new SkyPlayerData.Progress(0, 0, 0, ""), "", false, "");
        }

        @Override
        public void saveBatch(List<DirtyEntry<SkyPlayerData>> batch) {
            String upsert = t.upsertPlayer();
            t.db.writeTransactionVoid(s -> s.batch(upsert, batch, (p, entry) -> {
                SkyPlayerData d = entry.data();
                String safeName = d.name() == null ? "" : d.name();
                p.setString(1, entry.playerId().toString()).setString(2, safeName)
                        .setString(3, safeName.toLowerCase(Locale.ROOT)).setString(4, d.prefs().language())
                        .setString(5, d.prefs().mode()).setString(6, d.prefs().border())
                        .setInt(7, d.prefs().flight() ? 1 : 0).setLong(8, d.progress().createUntil())
                        .setLong(9, d.progress().resetUntil()).setInt(10, d.progress().resets())
                        .setString(11, d.progress().uses()).setString(12, d.pending())
                        .setInt(13, d.clear() ? 1 : 0).setString(14, d.evict());
            }));
        }
    }
}
