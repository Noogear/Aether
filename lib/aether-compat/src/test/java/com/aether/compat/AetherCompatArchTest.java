package com.aether.compat;

import com.aether.compat.bootstrap.CompatBootstrap;
import com.aether.core.arch.BytecodeArchGuard;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@code lib:aether-compat} bytecode isolation, package DAG, null-safety, and listener hygiene.
 */
final class AetherCompatArchTest {

    @Test
    void compatModuleIsolatesExternalTypesAndEnforcesStrictPackageDag() {
        BytecodeArchGuard guard = BytecodeArchGuard.scanMainClassesOf(CompatBootstrap.class);
        assertTrue(guard.classCount() >= 18);
        guard.assertNoPackageCycles("com.aether.compat");
        guard.assertAllPackagesNullMarked();
        guard.assertNoMutableStaticFields();
        guard.assertNoPublicListener();
        guard.assertPublicApiNeverExposes(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "it.unimi.dsi.fastutil.",
                "com.github.benmanes.caffeine.",
                "net.milkbowl.vault.",
                "me.clip.placeholderapi.",
                "net.luckperms.",
                "de.bluecolored.bluemap.",
                "com.flowpowered.",
                "net.momirealms.craftengine.",
                "net.skinsrestorer."
        ));
        guard.assertNoDependencyOn(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "ca.spottedleaf.concurrentutil.",
                "com.aether.engine.internal.",
                "com.aether.engine.ui.view.internal.",
                "io.netty.",
                "java.sql.",
                "javax.sql.",
                "com.zaxxer.hikari.",
                "org.yaml.snakeyaml.",
                "org.snakeyaml.",
                "com.github.retrooper.packetevents.",
                "io.github.retrooper.packetevents.",
                "net.momirealms.sparrow."
        ));
        guard.assertNoMethodCall("org.bukkit.inventory.ItemStack", "getItemMeta");
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.Server", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.Server", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.World", "getNearbyEntities");
        guard.assertNoMethodCall("org.bukkit.Material", "isAir");
    }
}
