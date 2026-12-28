package com.aether.sky.app.runtime;

import com.aether.core.registry.AetherRegistry;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.CompiledNamespace;
import com.aether.sky.api.Island;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import org.bukkit.OfflinePlayer;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

import static com.aether.sky.api.SkyPlaceholders.member;

record IslandPlaceholders(SkyRuntime sky, SessionRegistry sessions) {
    CompiledNamespace compile(AetherRegistry<CompiledNamespace> extensions) {
        var builder = CompiledNamespace.builder("aethersky")
                .exact("has_island", member(sky, "false", i -> "true"))
                .exact("island_id", member(sky, "", i -> i.id().toString()))
                .exact("island_name", member(sky, "", Island::name))
                .exact("island_owner", member(sky, "", this::owner))
                .exact("island_members", access("0", (e, id) -> Integer.toString(e.access().members().size())))
                .exact("island_members_count", access("0", (e, id) -> Integer.toString(e.access().members().size())))
                .exact("island_online_members", access("0", (e, id) -> online(e)))
                .exact("island_size_chunks", member(sky, "0", i -> Integer.toString(i.area().sizeChunks())))
                .exact("island_size", member(sky, "0", i -> Integer.toString(i.area().diameter())))
                .exact("island_max_size", member(sky, "0", i -> Integer.toString(i.area().maxSizeChunks() << 4)))
                .exact("island_locked", member(sky, "false", i -> Boolean.toString(sky.locked(i.id(), sky.primaryWorld()))))
                .exact("island_visitors_count", access("0", (e, id) -> Integer.toString(sky.repository().directory.visitors(e))))
                .exact("island_role", access("", (e, id) -> e.access().rank(id).template()))
                .exact("location_owner", current(this::owner))
                .exact("current_island_owner", current(this::owner))
                .exact("current_island_name", current(Island::name))
                .exact("player_border_color", this::border)
                .exact("player_border_enabled", p -> Boolean.toString(!"off".equals(border(p))));
        for (String name : java.util.List.of("growth", "bank", "warps")) {
            var holder = extensions.holder(name);
            builder.prefix(name + "_", (viewer, key) -> {
                var addon = holder.valueOrNull();
                return addon != null && sky.ready() ? addon.resolve(viewer, key) : null;
            });
        }
        return builder.fallback((viewer, key) -> {
            int split = key.indexOf('_');
            if (split <= 0 || !sky.ready()) return null;
            var addon = extensions.find(key.substring(0, split));
            return addon == null ? null : addon.resolve(viewer, key.substring(split + 1));
        }).build();
    }

    private String online(Entry entry) {
        int count = 0;
        for (var id : entry.access().members()) {
            if (sessions.onlinePlayer(id) != null) count++;
        }
        return Integer.toString(count);
    }

    private CompiledNamespace.ValueResolver access(String missing, BiFunction<Entry, UUID, String> value) {
        return player -> {
            if (player == null) return missing;
            UUID id = player.getUniqueId();
            var island = sky.member(id);
            var entry = island == null ? null : sky.repository().directory.entry(island.id());
            return entry == null || !entry.access().members().contains(id) ? missing : value.apply(entry, id);
        };
    }

    private CompiledNamespace.ValueResolver current(Function<Island, String> value) {
        return p -> {
            Island island = p == null ? null : sky.currentIsland(p.getUniqueId());
            return island == null ? "" : value.apply(island);
        };
    }

    private String owner(Island island) {
        var name = sky.playerName(island.owner());
        return name == null ? island.owner().toString() : name;
    }

    private String border(@Nullable OfflinePlayer player) {
        var data = player == null || !sky.ready() ? null : sky.storage().players().store.getCached(player.getUniqueId());
        return data == null ? sky.config.feedback().border() : data.prefs().border();
    }
}
