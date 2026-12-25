package com.aether.sky.app;

import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherModule;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.world.VoidWorldGenerator;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.sky.api.SkyService;
import org.bukkit.generator.ChunkGenerator;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** Registers the active game mode, island lifecycle and shared command roots. */
public final class AetherSkyPlugin extends AetherPlugin {
    private volatile @Nullable SkyRuntime sky;

    @Override
    protected List<AetherModule> modules() {
        return List.of(new AetherModule() {
            @Override public String moduleId() { return "aether-sky"; }
            @Override public List<Class<?>> requiredServices() {
                return List.of(
                        SessionRegistry.class,
                        SceneEngine.class,
                        PlayerSpatialService.class,
                        ProtectionService.class,
                        CombatProtectionService.class,
                        RegionQuotaService.class,
                        PlaceholderService.class,
                        SharedDatabaseRegistry.class,
                        BackgroundIoExecutor.class
                );
            }
            @Override public void install(ComponentContext context) {}
        });
    }

    @Override
    protected List<Object> components() {
        return List.of((ComponentLifecycle) this::start);
    }

    private void start(ComponentContext ctx) {
        SkyRuntime runtime = new SkyRuntime(this, ctx);
        sky = runtime;
        publishService(SkyService.class, runtime);
        runtime.install(ctx.scope());
    }

    @Override
    public @Nullable ChunkGenerator getDefaultWorldGenerator(String name, @Nullable String id) {
        var profile = sky == null ? null : sky.profile();
        if (profile == null) return null;
        for (var spec : profile.dimensions()) {
            if (spec.name().equals(name)) return new VoidWorldGenerator(spec.biome());
        }
        return null;
    }
}
