package com.aether.sky.addon.decor;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderService;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** One sample per visible shared text node. Online expansions run on the owner's region. */
final class HologramRefresh implements AutoCloseable {
    private final DecorPlugin plugin;
    private final SkyService sky;
    private final SceneHandle handle;
    private final UUID island;
    private final HologramStyle style;
    private final CompiledRichText template;
    private final String[] values;
    private final SessionRegistry sessions;
    private final PlaceholderService placeholders;
    private final Registration ticks;
    private final AtomicBoolean sampling = new AtomicBoolean();
    private volatile boolean closed;
    private volatile Component label;

    HologramRefresh(DecorPlugin plugin, SkyService sky, SceneHandle handle, UUID island, HologramStyle style,
                    CompiledRichText template) {
        this.plugin = plugin;
        this.sky = sky;
        this.handle = handle;
        this.island = island;
        this.style = style;
        this.template = template;
        values = new String[template.placeholderCount()];
        sessions = plugin.get(SessionRegistry.class);
        placeholders = plugin.get(PlaceholderService.class);
        label = Component.empty();
        ticks = plugin.get(ShardedEventLoopGroup.class).registerTick(island, style.refreshTicks(), this::refresh);
    }

    Component label() { return label; }

    // The first visibility pass can run after the scene has been installed. Do not wait an entire period.
    void prime() {
        try {
            request();
        } catch (RuntimeException error) {
            plugin.getSLF4JLogger().warn("Initial hologram sample failed for island {}, retrying on next refresh", island, error);
        }
    }

    private void refresh() {
        if (handle.viewerCount() != 0) request();
    }

    private void request() {
        if (closed || !handle.isAlive()) return;
        var current = sky.island(island);
        if (current == null || !sampling.compareAndSet(false, true)) return;
        UUID ownerUuid = current.owner();
        var online = sessions.onlinePlayer(ownerUuid);
        try {
            if (online == null) plugin.scheduler().runGlobal(() -> sample(ownerUuid, null));
            else plugin.scheduler().runOnEntity(online, () -> sample(ownerUuid, online), () -> sampling.set(false));
        } catch (RuntimeException e) {
            sampling.set(false);
            throw e;
        }
    }

    private void sample(UUID ownerUuid, @Nullable Player online) {
        try {
            if (closed || !handle.isAlive() || sessions.onlinePlayer(ownerUuid) != online) return;
            var subject = online != null ? online : Bukkit.getOfflinePlayer(ownerUuid);
            if (online == null && subject instanceof Player) return;
            if (!template.sampleInto(placeholders, subject, null, values)) return;
            var current = sky.island(island);
            if (closed || current == null || !ownerUuid.equals(current.owner())) {
                java.util.Arrays.fill(values, null);
                return;
            }
            Component next = template.renderFromValues(values);
            handle.updateNode(0, style.node(next));
            label = next;
        } catch (RuntimeException error) {
            java.util.Arrays.fill(values, null);
            throw error;
        } finally {
            sampling.set(false);
        }
    }

    @Override public void close() {
        closed = true;
        ticks.close();
    }
}
