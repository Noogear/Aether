package com.aether.sky.addon.skyblock;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneOptions;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.text.CompiledRichText;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** Retains a single public scene per occupied island, recreating it on entry after idle eviction. */
final class WelcomeDisplays {
    record Settings(boolean enabled, double offset, @Nullable CompiledRichText lines, boolean needsOwner) {
        static Settings compile(boolean enabled, double offset, List<String> lines) {
            return new Settings(enabled, offset, lines.isEmpty() ? null : CompiledRichText.compile(String.join("\n", lines)),
                    lines.stream().anyMatch(line -> line.toLowerCase(Locale.ROOT).contains("<owner>")));
        }

        Component message(SkyService sky, Island island, @Nullable String resolved) {
            String menu = sky.commands().command("menu", "");
            if (lines == null) return sky.message("addons.welcome", island.displayName(), menu);
            String owner = Objects.requireNonNullElse(resolved, island.owner().toString());
            return lines.render(Placeholder.unparsed("owner", owner), Placeholder.unparsed("menu", menu));
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(WelcomeDisplays.class);

    // A refresh only touches slots from the settings revision it observed, including after a reload.
    static final class Generation implements AutoCloseable {
        final Settings settings;
        private final Map<UUID, ResourceScope> scenes = new ConcurrentHashMap<>();
        private volatile boolean retired;

        Generation(Settings settings) { this.settings = settings; }

        @Nullable ResourceScope reserve(UUID id) {
            if (retired || !settings.enabled() || scenes.containsKey(id)) return null;
            var slot = new ResourceScope(error -> LOG.warn("Could not close welcome display {}", id, error));
            if (scenes.putIfAbsent(id, slot) != null) return null;
            if (!retired) return slot;
            discard(id, slot);
            return null;
        }

        void retain(Set<UUID> occupied) {
            scenes.forEach((id, slot) -> {
                if (!occupied.contains(id)) discard(id, slot);
            });
        }

        void discard(UUID id, ResourceScope slot) {
            if (scenes.remove(id, slot)) slot.close();
        }

        void hide(UUID id) {
            var slot = scenes.remove(id);
            if (slot != null) slot.close();
        }

        @Override public void close() {
            retired = true;
            scenes.forEach(this::discard);
        }
    }

    private final SkyblockPlugin plugin;
    private final SkyService sky;
    private final AtomicReference<@Nullable Generation> active;

    WelcomeDisplays(SkyblockPlugin plugin, SkyService sky, Settings initial) {
        this.plugin = plugin;
        this.sky = sky;
        active = new AtomicReference<>(new Generation(initial));
    }

    void install(ResourceScope scope) {
        scope.onClose(() -> {
            var previous = active.getAndSet(null);
            if (previous != null) previous.close();
        });
        scope.own(sky.onIslandEnter(id -> {
            var current = active.get();
            if (current != null) enter(current, id);
        }));
        scope.own(sky.onReady(this::refresh));
        scope.own(plugin.scheduler().runAsyncRepeating(30_000L, 30_000L, this::refresh));
    }

    void reload(Settings settings) {
        var next = new Generation(settings);
        var previous = active.getAndUpdate(current -> current == null ? null : next);
        if (previous == null) return;
        previous.close();
        refresh();
    }

    private void refresh() {
        var current = active.get();
        if (current == null || !current.settings.enabled() || !sky.ready()) return;
        var occupied = sky.occupiedIslands();
        current.retain(occupied);
        occupied.forEach(id -> enter(current, id));
    }

    void changed(SkyEvents.Changed event) {
        var current = active.get();
        if (current == null || !current.settings.enabled()) return;
        UUID id = event.island().id();
        switch (event.kind()) {
            case DELETE, PURGE -> current.hide(id);
            case RESET, RESTORE, TRANSFER, RENAME, CREATE -> {
                current.hide(id);
                if (sky.occupiedIslands().contains(id)) enter(current, id);
            }
            default -> { }
        }
    }

    private void enter(Generation current, UUID id) {
        var slot = current.reserve(id);
        if (slot == null) return;
        try {
            var island = sky.island(id);
            if (island == null) {
                current.discard(id, slot);
                return;
            }
            CompletableFuture<@Nullable String> name = current.settings.needsOwner()
                    ? sky.resolvePlayerName(island.owner()) : CompletableFuture.completedFuture(null);
            name.handle((owner, error) -> {
                if (error != null) LOG.warn("Cannot resolve owner of {}", id, error);
                return show(slot, current, island, owner);
            }).whenComplete((shown, failure) -> {
                if (failure != null && !slot.isClosed()) LOG.warn("Cannot create welcome display for {}", id, failure);
                if (!Boolean.TRUE.equals(shown)) current.discard(id, slot);
            });
        } catch (RuntimeException | Error failure) {
            current.discard(id, slot);
            throw failure;
        }
    }

    private boolean show(ResourceScope slot, Generation current, Island island, @Nullable String owner) {
        if (active.get() != current || slot.isClosed()) return false;
        var settings = current.settings;
        var fresh = sky.island(island.id());
        if (fresh == null || !island.owner().equals(fresh.owner())) return false;
        var area = fresh.area();
        for (World world : sky.worlds()) {
            var dim = sky.dimension(world);
            if (dim == null || dim.environment() != World.Environment.NORMAL) continue;
            var text = SceneSpec.TextNode.simple(settings.message(sky, fresh, owner));
            slot.own(plugin.get(SceneEngine.class).spawn(world, area.anchorX() + 0.5,
                    area.baseY() + settings.offset(), area.anchorZ() + 0.5, 0, 0,
                    List.of(text), SceneOptions.DEFAULT.withViewRadius(32)));
            return true;
        }
        return false;
    }
}
