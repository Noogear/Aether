package com.aether.pets.app;

import com.aether.core.arch.BytecodeArchGuard;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlDialect;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.player.PlayerDataStore;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetService;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.storage.PetDatabaseCodec;
import org.bukkit.GameMode;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherPetsPhase1Test {

    @Test
    void bytecodeArchGuardEnforcesV3Constitution() {
        BytecodeArchGuard appGuard = BytecodeArchGuard.scanMainClassesOf(AetherPetsPlugin.class);
        assertTrue(appGuard.classCount() >= 6);
        assertCommonArchitecture(appGuard, "com.aether.pets.app");

        BytecodeArchGuard apiGuard = BytecodeArchGuard.scanMainClassesOf(PetService.class);
        assertTrue(apiGuard.classCount() >= 8);
        assertCommonArchitecture(apiGuard, "com.aether.pets.api");
        apiGuard.assertNoDependencyOn(List.of("com.aether.pets.app."));
    }

    @Test
    void defaultConfigAndLangResourcesDecodeWithZeroErrorsAndWarnings(@TempDir Path tempDir) {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        PetsConfig cfg = PetsConfig.codec(tempDir).decode(
                YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/config.yml")),
                diag
        );
        assertEquals(0, diag.errorCount(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        assertNotNull(cfg);
        assertEquals(SqlDialect.SQLITE, cfg.database().dialect());
        assertTrue(cfg.core().menus().enabled());
        assertEquals(PetMode.COMFORT_HOVER, cfg.core().settings().defaultMode());
        assertEquals(0.85D, cfg.runtime().headMount().scaleMultiplier(), 1e-9D);
        assertEquals(24, cfg.runtime().performance().crowd().maxVisibleOtherPets());
        assertEquals(16.0D, cfg.runtime().performance().crowd().farMoveRadius(), 1e-9D);
        assertEquals(4, cfg.runtime().performance().crowd().farMoveIntervalTicks());
        assertEquals(2, cfg.runtime().performance().lodIdleIntervalTicks());
        assertEquals(60_000L, cfg.runtime().performance().autoSaveIntervalMs());
        assertTrue(cfg.core().settings().worldFilter().isWorldAllowed("world"));
        assertFalse(cfg.core().settings().worldFilter().isWorldAllowed("BLACKLISTED_WORLD"));
        assertEquals(Set.of(GameMode.SPECTATOR), cfg.core().visibility().hiddenGamemodes());
        assertEquals(Display.Billboard.VERTICAL, cfg.visual().nametag().billboard());
        assertEquals(ItemDisplay.ItemDisplayTransform.FIXED, cfg.visual().visual().itemDisplayTransform());

        // Invalid cross-field / mode / regex configs report errors cleanly
        ConfigDiagnostics badMode = new ConfigDiagnostics();
        assertNull(PetsConfig.codec(tempDir).decode(
                YamlLoader.parseString("settings:\n  default-mode: \"fly_moon\""), badMode));
        assertTrue(badMode.errorCount() >= 1);

        ConfigDiagnostics badRadii = new ConfigDiagnostics();
        assertNull(PetsConfig.codec(tempDir).decode(
                YamlLoader.parseString("movement:\n  comfort-radius: 1.5\n  stop-radius: 3.0"), badRadii));
        assertTrue(badRadii.errorCount() >= 1);

        ConfigDiagnostics badNick = new ConfigDiagnostics();
        assertNull(PetsConfig.codec(tempDir).decode(
                YamlLoader.parseString("nickname:\n  min-length: 10\n  max-length: 4\n  allowed-pattern: \"[unclosed\""), badNick));
        assertTrue(badNick.errorCount() >= 1);

        ConfigDiagnostics badEnums = new ConfigDiagnostics();
        assertNull(PetsConfig.codec(tempDir).decode(
                YamlLoader.parseString("""
                        visibility:
                          hidden-gamemodes: [SPECTATER]
                        nametag:
                          billboard: DIAGONAL
                        visual:
                          item-display-transform: SIDEWAYS
                        """), badEnums));
        assertTrue(badEnums.errorCount() >= 3);

        // Both bundled locale files parse cleanly
        assertFalse(YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/lang/zh_cn/messages.yml")).keys().isEmpty());
        assertFalse(YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/lang/en_us/messages.yml")).keys().isEmpty());
    }

    @Test
    void sqlitePlayerDataStoreRoundTripsPreferencesModeAndScopedEquipment(@TempDir Path tempDir) throws Exception {
        for (PetMode mode : PetMode.values()) {
            assertEquals(mode, PetMode.parse(mode.id()));
            assertEquals(mode, PetMode.parse(mode.name()));
        }
        assertEquals(PetMode.COMFORT_HOVER, PetMode.parse("hover"));
        assertEquals(PetMode.SHOULDER_FOLLOW, PetMode.parse("shoulder"));
        assertEquals(PetMode.HEAD_MOUNT, PetMode.parse("head-mount"));
        assertNull(PetMode.parse("perch_left"));
        assertNull(PetMode.parse("left"));
        assertNull(PetMode.parse("right"));
        assertNull(PetMode.parse("invalid"));
        assertEquals(PetMode.SHOULDER_FOLLOW, PetMode.COMFORT_HOVER.cycle());
        assertEquals(PetMode.HEAD_MOUNT, PetMode.SHOULDER_FOLLOW.cycle());
        assertEquals(PetMode.COMFORT_HOVER, PetMode.HEAD_MOUNT.cycle());

        PetsConfig cfg = PetsConfig.codec(tempDir).decodeOrThrow(
                YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/config.yml"))
        );
        Path dbFile = tempDir.resolve("data/pets.db");
        Files.createDirectories(dbFile.getParent());
        UUID playerId = UUID.randomUUID();

        try (BackgroundIoExecutor io = new BackgroundIoExecutor("pets-test-io", 4);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, PetsConfig.DEFAULT_POOL_NAME), io)) {
            var schema = new PetDatabaseCodec(pool, () -> cfg.core().settings());
            schema.migrate();
            schema.migrate();
            PetDatabaseCodec codec = new PetDatabaseCodec(pool, () -> cfg.core().settings());
            try (PlayerDataStore<PetUserData> store = new PlayerDataStore<>(
                    codec, io, PlayerDataStore.Options.DEFAULT, ex -> {
                throw new AssertionError(ex);
            })) {
                PetUserData initial = store.attachAsync(playerId, "Alice").join();
                assertEquals("allay", initial.selectedPetId());
                assertEquals(PetMode.COMFORT_HOVER, initial.mode());

                PetUserData updated = store.mutateLoaded(playerId, data -> data
                        .withSelectedPet("wolf")
                        .withEnabled(false)
                        .withNickname("<aqua>Fluffy</aqua>")
                        .withNicknameVisible(true)
                        .withRandomOnRespawn(true)
                        .withMode(PetMode.HEAD_MOUNT)
                        .withHideOthers(true)
                        .withEquipmentForPet("Wolf", "helmet", "BASE64_HELM")
                        .withEquipmentForPet("cat", "main_hand", "BASE64_FISH")
                        .withoutEquipmentForPet("cat"));
                // Verify copy-on-write immutability of prior snapshot
                assertEquals("allay", initial.selectedPetId());
                assertTrue(initial.customEquipment().isEmpty());
                assertEquals(Map.of("helmet", "BASE64_HELM"), updated.equipmentForPet("wolf"));

                codec.commitEquipment(initial, updated, null, null).get(5, TimeUnit.SECONDS);
                store.releasePlayer(playerId);
                store.flushAsync().get(5, TimeUnit.SECONDS);
            }
        }

        // Cold restart verifies durable persistence of preferences, mode, and scoped equipment
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("pets-reload-io", 4);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, PetsConfig.DEFAULT_POOL_NAME), io)) {
            PetDatabaseCodec codec = new PetDatabaseCodec(pool, () -> cfg.core().settings());
            try (PlayerDataStore<PetUserData> store = new PlayerDataStore<>(
                    codec, io, PlayerDataStore.Options.DEFAULT, ex -> {
                throw new AssertionError(ex);
            })) {
                PetUserData reloaded = store.attachAsync(playerId, "Alice").join();
                assertEquals("wolf", reloaded.selectedPetId());
                assertFalse(reloaded.enabled());
                assertEquals("<aqua>Fluffy</aqua>", reloaded.nickname());
                assertTrue(reloaded.nicknameVisible());
                assertTrue(reloaded.randomOnRespawn());
                assertEquals(PetMode.HEAD_MOUNT, reloaded.mode());
                assertTrue(reloaded.hideOthers());
                assertEquals("BASE64_HELM", reloaded.equipmentForPet("wolf", "helmet"));
                assertNull(reloaded.equipmentForPet("cat", "main_hand"));
            }
        }
    }

    private static void assertCommonArchitecture(BytecodeArchGuard guard, String rootPkg) {
        guard.assertNoPackageCycles(rootPkg);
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
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.Server", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.Server", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.World", "getNearbyEntities");
        guard.assertNoMethodCall("org.bukkit.inventory.ItemStack", "getItemMeta");
    }

    @Test
    void configuredTablesAreUsedByTheDatabaseCodec(@TempDir Path dir) throws Exception {
        try (var stream = AetherPetsPlugin.class.getResourceAsStream("/config.yml")) {
            var yaml = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    .replace("aether_pet_profiles", "accounts_one")
                    .replace("aether_pet_loadouts", "items_one")
                    .replace("aether_pet_transfers", "audit_one");
            var cfg = PetsConfig.codec(dir).decodeOrThrow(YamlLoader.parseString(yaml));
            assertEquals(List.of("accounts_one", "items_one", "audit_one"), PetsConfig.tableNames(cfg.database().tables()));
            try (var io = new BackgroundIoExecutor("tables", 1); var pool = new DatabasePool(cfg.database(), io)) {
                var codec = new PetDatabaseCodec(pool, () -> cfg.core().settings());
                codec.migrate();
                assertEquals(cfg.database().tables(), pool.tables());
                var data = codec.createDefault(UUID.randomUUID(), "Test");
                codec.saveBatch(List.of(new com.aether.gameplay.player.PlayerDataCodec.DirtyEntry<>(data.uuid(), data)));
                assertEquals(data, codec.load(data.uuid()));
            }
        }
    }
}
