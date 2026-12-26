package com.aether.host;

import net.kyori.adventure.translation.GlobalTranslator;
import java.util.Locale;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import com.aether.engine.text.MessageBundle;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.TxChannel;
import com.aether.core.arch.BytecodeArchGuard;
import com.aether.core.registry.RegistryHub;
import com.aether.core.registry.RegistrySnapshot;
import com.aether.engine.registry.EngineRegistries;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherHostTest {

    @Test
    void sharedEconomyLabelsCoverEveryErrorAndChannel(@TempDir Path dir) {
        try (var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            new MessageBundle("host", dir, path -> getClass().getResourceAsStream("/" + path), scope);
            for (var error : EconomyError.values()) {
                var message = error.message();
                assertFalse(MessageBundle.hasTranslation(GlobalTranslator.render(message, Locale.US)), error.name());
                assertFalse(MessageBundle.hasTranslation(GlobalTranslator.render(message, Locale.CHINA)), error.name());
            }
            for (var channel : TxChannel.values()) {
                var message = channel.message();
                assertFalse(MessageBundle.hasTranslation(GlobalTranslator.render(message, Locale.UK)), channel.name());
                assertFalse(MessageBundle.hasTranslation(GlobalTranslator.render(message, Locale.CHINA)), channel.name());
            }
            assertEquals("余额不足", MessageBundle.plain(null, EconomyError.INSUFFICIENT_FUNDS.message()));
        }
    }

    @Test
    void hostLoadsManagedLibraryCoordinatesAndHasZeroNmsDependencies() {
        List<String> coords = AetherLibLoader.loadCoordinates();
        assertTrue(coords.stream().anyMatch(c -> c.startsWith("com.zaxxer:HikariCP:")));
        assertTrue(coords.stream().anyMatch(c -> c.startsWith("com.github.ben-manes.caffeine:caffeine:")));
        assertTrue(coords.stream().anyMatch(c -> c.startsWith("org.xerial:sqlite-jdbc:")));

        BytecodeArchGuard guard = BytecodeArchGuard.scanMainClassesOf(AetherHostPlugin.class);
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

    @Test
    void bootstrapCreatesExpectedDefaultRegistriesOnly() {
        try (RegistryHub hub = AetherBootstrap.createDefaultHub()) {
            List<RegistrySnapshot> snapshots = hub.inspectAll();
            assertEquals(10, snapshots.size());
            Set<String> ids = snapshots.stream()
                    .map(s -> s.id().path())
                    .collect(Collectors.toSet());
            assertEquals(Set.of(
                    "item_provider",
                    "item_spec",
                    "block_provider",
                    "view_mode",
                    "dialog_body_codec",
                    "dialog_input_codec",
                    "protection_provider",
                    "team_relation_provider",
                    "combat_provider",
                    "region_quota_provider"
            ), ids);
            assertEquals(2, hub.registry(EngineRegistries.VIEW_MODE).size());
            assertEquals(2, hub.registry(EngineRegistries.DIALOG_BODY_CODEC).size());
            assertEquals(4, hub.registry(EngineRegistries.DIALOG_INPUT_CODEC).size());
            assertFalse(ids.contains("action_type"));
            assertFalse(ids.contains("config_parser"));
            assertFalse(ids.contains("template_arg"));
            assertFalse(ids.contains("item_view_processor"));
            assertFalse(ids.contains("item_migration"));
        }
    }
}
