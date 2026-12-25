package com.aether.host;

import com.aether.core.arch.BytecodeArchGuard;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherHostTest {

    @Test
    void hostLoadsManagedLibraryCoordinatesAndHasZeroNmsDependencies() {
        List<String> coords = AetherLibLoader.loadCoordinates();
        assertTrue(coords.stream().anyMatch(c -> c.startsWith("com.zaxxer:HikariCP:")));
        assertTrue(coords.stream().anyMatch(c -> c.startsWith("com.github.ben-manes.caffeine:caffeine:")));
        assertTrue(coords.stream().anyMatch(c -> c.startsWith("org.xerial:sqlite-jdbc:")));

        BytecodeArchGuard guard = BytecodeArchGuard.scanMainClassesOf(AetherLibPlugin.class);
        guard.assertNoPackageCycles("com.aether.host");
        guard.assertAllPackagesNullMarked();
        guard.assertNoMutableStaticFields();
        guard.assertNoPublicListener();
        guard.assertNoDirectSubclassOf("org.bukkit.plugin.java.JavaPlugin");
        guard.assertPublicApiNeverExposes(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "it.unimi.dsi.fastutil.",
                "com.github.benmanes.caffeine.",
                "net.milkbowl.vault.",
                "me.clip.placeholderapi.",
                "net.luckperms.api.",
                "de.bluecolored.bluemap.",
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
                "net.momirealms.sparrow.",
                "net.milkbowl.vault.",
                "me.clip.placeholderapi.",
                "net.luckperms.api.",
                "de.bluecolored.bluemap.",
                "net.momirealms.craftengine.",
                "net.skinsrestorer."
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
