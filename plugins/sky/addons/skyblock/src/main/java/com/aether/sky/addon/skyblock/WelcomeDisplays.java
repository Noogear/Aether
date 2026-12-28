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

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Retains a single public scene per occupied island, recreating it on entry after idle eviction. */
final class WelcomeDisplays {
    record Settings(boolean enabled, double offset, @Nullable CompiledRichText lines, boolean needsOwner) {
        static Settings compile(boolean enabled, double offset, List<String> lines) {
            return new Settings(enabled, offset, lines.isEmpty() ? null : CompiledRichText.compile(String.join("\n", lines)),
                    lines.stream().anyMatch(line -> line.contains("<owner>")));
        }

        Component message(SkyService sky, Island island, @Nullable String resolved) {
            String menu = sky.commands().command("menu", "");
            if (lines == null) return sky.message("addons.welcome", island.displayName(), menu);
            String owner = Objects.requireNonNullElse(resolved, island.owner().toString());
            return lines.render(Placeholder.unparsed("owner", owner), Placeholder.unparsed("menu", menu));
        }
    }

    private final SkyblockPlugin plugin;
    private final SkyService sky;
    private final Supplier<Settings> current;
    private final Map<UUID, ResourceScope> scenes = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private volatile @Nullable Settings applied;

    WelcomeDisplays(SkyblockPlugin plugin, SkyService sky, Supplier<Settings> current) {
        this.plugin = plugin;
        this.sky = sky;
        this.current = current;
    }

    void install(ResourceScope scope) {
        scope.onClose(() -> {
            closed = true;
            scenes.keySet().forEach(this::hide);
        });
        scope.own(sky.onIslandEnter(this::enter));
        scope.own(sky.onReady(this::refresh));
        scope.own(plugin.scheduler().runAsyncRepeating(30_000L, 30_000L, this::refresh));
    }

    void refresh() {
        if (closed || !sky.ready()) return;
        Settings settings = current.get();
        boolean changed = applied != settings;
        applied = settings;
        var occupied = sky.occupiedIslands();
        scenes.forEach((id, scene) -> {
            if (changed || !occupied.contains(id)) hide(id);
        });
        if (settings.enabled()) occupied.forEach(this::enter);
    }

    void changed(SkyEvents.Changed event) {
        UUID id = event.island().id();
        switch (event.kind()) {
            case DELETE, PURGE -> hide(id);
            case RESET, RESTORE, TRANSFER, RENAME, CREATE -> {
                hide(id);
                if (sky.occupiedIslands().contains(id)) enter(id);
            }
            default -> { }
        }
    }

    private void enter(UUID id) {
        if (closed || scenes.containsKey(id)) return;
        Settings settings = current.get();
        if (!settings.enabled()) return;
        var island = sky.island(id);
        if (island == null) return;
        var slot = new ResourceScope(error -> plugin.getSLF4JLogger().warn("Could not close welcome display {}", id, error));
        if (scenes.putIfAbsent(id, slot) != null) return;
        if (closed) {
            hide(id);
            return;
        }
        CompletableFuture<@Nullable String> name = settings.needsOwner()
                ? sky.resolvePlayerName(island.owner()) : CompletableFuture.completedFuture(null);
        name.handle((owner, error) -> {
            if (error != null) plugin.getSLF4JLogger().warn("Cannot resolve owner of {}", id, error);
            return show(slot, settings, island, owner);
        }).whenComplete((shown, failure) -> {
            if (failure != null) plugin.getSLF4JLogger().warn("Cannot create welcome display for {}", id, failure);
            if (!Boolean.TRUE.equals(shown) && scenes.remove(id, slot)) slot.close();
        });
    }

    private boolean show(ResourceScope slot, Settings settings, Island island, @Nullable String owner) {
        if (closed || slot.isClosed() || current.get() != settings) return false;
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

    private void hide(UUID id) {
        var entry = scenes.remove(id);
        if (entry != null) entry.close();
    }
}
