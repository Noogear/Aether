package com.aether.sky.app;

import com.aether.core.arch.BytecodeArchGuard;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

final class SkyArchitectureTest {
    @Test
    void islandStateAndPolicyStayIndependentOfOrchestration() {
        var guard = BytecodeArchGuard.scanMainClassesOf(AetherSkyPlugin.class);
        String app = "com.aether.sky.app.";
        guard.assertNoDependencyOn(app + "island", List.of("org.bukkit.", app + "permission", app + "repository",
                app + "storage", app + "protection", app + "runtime", app + "ui"));
        guard.assertNoDependencyOn(app + "permission", List.of(app + "repository", app + "protection", app + "i18n"));
        for (String component : List.of("permission", "repository", "protection", "team", "world", "snapshot",
                "blueprint", "integration", "storage", "i18n")) {
            guard.assertNoDependencyOn(app + component, List.of(app + "runtime", app + "ui"));
        }
        guard.assertNoDependencyOn(app + "runtime", List.of(app + "ui"));
    }

    @Test
    void verifySkyModules() {
        for (var anchor : List.of(AetherSkyPlugin.class, com.aether.sky.api.SkyService.class,
                com.aether.sky.domain.SpiralGrid.class, com.aether.sky.addon.bank.BankPlugin.class,
                com.aether.sky.addon.biomes.BiomesPlugin.class, com.aether.sky.addon.decor.DecorPlugin.class,
                com.aether.sky.addon.growth.GrowthPlugin.class, com.aether.sky.addon.skyblock.SkyblockPlugin.class,
                com.aether.sky.addon.warps.WarpsPlugin.class)) {
            var guard = BytecodeArchGuard.scanMainClassesOf(anchor);
            assertTrue(guard.classCount() > 0);
            guard.assertNoPackageCycles("com.aether.sky");
            guard.assertAllPackagesNullMarked();
            guard.assertNoMutableStaticFields();
            guard.assertNoPublicListener();
            guard.assertNoDirectSubclassOf("org.bukkit.plugin.java.JavaPlugin");
            guard.assertPublicApiNeverExposes(List.of("net.minecraft.", "org.bukkit.craftbukkit.",
                    "it.unimi.dsi.fastutil.", "com.github.benmanes.caffeine.", "java.sql."));
            guard.assertNoDependencyOn(List.of("net.minecraft.", "org.bukkit.craftbukkit.", "com.aether.engine.internal.",
                    "com.aether.engine.ui.view.internal.", "java.sql.", "io.netty."));
        }
    }
}
