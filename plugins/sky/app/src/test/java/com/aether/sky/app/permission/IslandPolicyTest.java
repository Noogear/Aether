package com.aether.sky.app.permission;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import com.aether.sky.app.policy.PermissionPolicyConfig.Overrides;
import com.aether.sky.app.policy.PermissionPolicyConfig.PresetSpec;
import com.aether.sky.app.policy.PermissionPolicyConfig.TemplateSeed;
import com.aether.sky.app.policy.PermissionPolicyConfig.WorldPolicySpec;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.TriStateBitSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.aether.sky.domain.TriStateBitSet.Value.*;
import static org.junit.jupiter.api.Assertions.*;

final class IslandPolicyTest {
    private static final String MAIN_WORLD = "sky_islands";
    @TempDir Path folder;
    private final IslandPermissions flags = PermissionFixture.create();

    @BeforeEach
    void seedFlags() {
        try (var io = new BackgroundIoExecutor("flag-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            db.writeTransactionVoid(s -> flags.persist(t, s));
        }
    }

    @Test
    void compiledFluidMatchesAll216PrecedenceCases() {
        var live = flags.currentState();
        var fluid = flags.requireFlag("water_flow");
        var states = TriStateBitSet.Value.values();
        for (var parent : states) {
            for (var child : states) {
                for (var fallback : states) {
                    for (boolean seeded : new boolean[]{false, true}) {
                        var cfg = fluidPolicy(parent, child, fallback, seeded);
                        var policy = new IslandPolicy(cfg, cfg, live.flagsById(), live.orderedFlags(), live.global().classifier());
                        var rule = policy.rule(Key.WATER_FLOW);
                        for (int row = -1; row < states.length; row++) {
                            var bits = row < 0 ? null : TriStateBitSet.EMPTY.with(fluid.id(), states[row]);
                            var local = bits == null ? (seeded ? ALLOW : INHERIT) : bits.value(fluid.id());
                            var inherited = local == INHERIT ? fallback : local;
                            boolean expected = parent != DENY && (child == INHERIT ? inherited : child) == ALLOW;
                            assertEquals(expected, rule.allows(bits));
                        }
                    }
                }
            }
        }
    }

    private CompiledWorldPolicy fluidPolicy(TriStateBitSet.Value parent, TriStateBitSet.Value child,
                                             TriStateBitSet.Value fallback, boolean seeded) {
        var forced = new java.util.HashMap<String, TriStateBitSet.Value>();
        if (parent != INHERIT) forced.put("environment", parent);
        if (child != INHERIT) forced.put("water_flow", child);
        Map<String, TriStateBitSet.Value> defaults = fallback == INHERIT ? Map.of() : Map.of("water_flow", fallback);
        var preset = new PresetSpec("test", org.bukkit.Material.CHEST, false, List.of(), List.of(), Map.of(), Map.of());
        var seed = new TemplateSeed(Map.of(), seeded ? List.of("water_flow") : List.of(), "test", Map.of("test", preset));
        var cfg = new WorldPolicySpec(MAIN_WORLD, Map.of(), new Overrides(forced, defaults, Map.of()), seed);
        return CompiledWorldPolicy.compile(cfg, key -> flags.flag(key) != null, flags::id, Set.of());
    }

    @Test
    void ownerProofIncludesCustomDefaultsSecondaryFlagsAndHandItems() {
        var cfg = PermissionPolicyConfig.parse(YamlLoader.parseString("""
                global:
                  forced: {spawner: DENY, custom: DENY}
                """), new ConfigDiagnostics());
        var routes = ProtectionRuleConfig.parse(YamlLoader.parseString("""
                break:
                  - {targets: ["block:test:machine:*"], permission: [break, custom]}
                use-item:
                  - {targets: [STICK], permission: spawner}
                """), new ConfigDiagnostics());
        try (var io = new BackgroundIoExecutor("proof", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "sky"), io)) {
            var files = new IslandPermissions.PolicyFiles(cfg, routes);
            var policy = db.read(s -> flags.preparePolicy(files, new SkySchema(db), s)).policy(MAIN_WORLD);
            assertFalse(policy.owner().unrestricted(0, ActionSlot.BREAK));
            assertFalse(policy.owner().unrestricted(0, ActionSlot.INTERACT_BLOCK));
            assertFalse(policy.owner().unrestricted(0, ActionSlot.INTERACT_ENTITY));
            assertTrue(policy.owner().unrestricted(0, ActionSlot.PLACE));
            assertFalse(policy.owner().unrestricted(0, ProtectionAction.CUSTOM_BLOCK_PLACE, policy.classifier()));
            assertFalse(policy.owner().unrestricted(0, ProtectionAction.BREAK, policy.classifier()));
            assertFalse(policy.owner().unrestricted(0, ProtectionAction.DAMAGE_PLAYER, policy.classifier()));
        }
    }
}
