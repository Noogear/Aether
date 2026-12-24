package com.aether.sky.app.player;

import com.aether.sky.app.AetherSkyPlugin;
import com.aether.sky.app.i18n.SkyMessages;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.api.SkyProblem;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.common.BatchedPlayerNotifier;
import com.aether.gameplay.player.PlayerDataCodec;
import com.aether.gameplay.player.PlayerDataStore;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;

/** Loads and persists player state through the shared player data store. */
public final class SkyPlayers implements PlayerDataCodec<SkyPlayerData> {
    public final PlayerDataStore<SkyPlayerData> store;
    private final SkySchema t;
    private record Notice(String locale, String text) {}
    private final SkyMessages labels;
    private final BatchedPlayerNotifier<Notice> messages;

    public SkyPlayers(AetherSkyPlugin plugin, SkySchema tables, ResourceScope scope, SkyMessages labels) {
        this.labels = labels;
        t = tables;
        store = scope.own(new PlayerDataStore<>(this, plugin.io(BackgroundIoExecutor.IoDomain.DATABASE),
                PlayerDataStore.Options.DEFAULT, ex -> plugin.getSLF4JLogger().error("Sky player data", ex)));
        scope.own(store.registerEvents(plugin));
        scope.own(store.enableAutoFlush(plugin.scheduler(), 3000));
        messages = scope.own(new BatchedPlayerNotifier<>((a, b) -> new Notice(b.locale, labels.text(b.locale, "alert", a.text, b.text)),
                n -> Component.text(n.text), BatchedPlayerNotifier.chatDelivery()));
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

    public void notify(UUID id, java.util.function.Function<String, String> render) {
        var current = store.getOnline(id);
        if (current != null) messages.record(id, new Notice(current.prefs().language(), render.apply(current.prefs().language())));
        else store.mutateAsync(id, "", data -> data.notify(labels, render.apply(data.prefs().language())));
    }

    public void joined(Player player) {
        UUID id = player.getUniqueId();
        SkyPlayerData data = current(player);
        if (!data.pending().isBlank()) messages.record(id, new Notice(data.prefs().language(), data.pending()));
        store.mutateLoaded(id, old -> old.entered(player.getName()));
    }

    public CompletableFuture<@Nullable UUID> byName(String name) {
        return t.db.readAsync(s -> s.queryOne("SELECT player_uuid FROM " + t.players + " WHERE last_name=?",
                p -> p.setString(1, name), row -> UUID.fromString(row.getString(1))));
    }

    @Override
    public @Nullable SkyPlayerData load(UUID id) {
        return t.db.read(s -> s.queryOne("SELECT last_name,language,is_mode,border_color,flight,create_until,reset_until,resets," +
                "uses_blob,pending,clear_pending,evict_pending FROM " + t.players + " WHERE player_uuid=?",
                p -> p.setString(1, id.toString()), r -> new SkyPlayerData(r.getString(1),
                        new SkyPlayerData.Preferences(r.getString(2), r.getString(3), r.getString(4), r.getInt(5) != 0),
                        new SkyPlayerData.Progress(r.getLong(6), r.getLong(7), r.getInt(8), r.getString(9)),
                        r.getString(10), r.getInt(11) != 0, r.getString(12))));
    }

    @Override
    public SkyPlayerData createDefault(UUID id, String name) {
        return new SkyPlayerData(name, new SkyPlayerData.Preferences("zh_cn", "smart", "blue", false),
                new SkyPlayerData.Progress(0, 0, 0, ""), "", false, "");
    }

    @Override
    public void saveBatch(List<DirtyEntry<SkyPlayerData>> batch) {
        t.db.writeTransactionVoid(s -> {
            s.batch("DELETE FROM " + t.players + " WHERE player_uuid=?", batch, (p, entry) -> p.setString(1, entry.playerId().toString()));
            s.batch("INSERT INTO " + t.players + " (player_uuid,last_name,language,is_mode,border_color,flight,create_until," +
                    "reset_until,resets,uses_blob,pending,clear_pending,evict_pending) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)", batch, (p, entry) -> {
                var d = entry.data();
                p.setString(1, entry.playerId().toString()).setString(2, d.name()).setString(3, d.prefs().language())
                        .setString(4, d.prefs().mode()).setString(5, d.prefs().border()).setInt(6, d.prefs().flight() ? 1 : 0)
                        .setLong(7, d.progress().createUntil()).setLong(8, d.progress().resetUntil()).setInt(9, d.progress().resets())
                        .setString(10, d.progress().uses()).setString(11, d.pending()).setInt(12, d.clear() ? 1 : 0).setString(13, d.evict());
            });
        });
    }
}
