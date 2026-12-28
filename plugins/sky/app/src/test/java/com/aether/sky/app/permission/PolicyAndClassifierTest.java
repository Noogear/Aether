package com.aether.sky.app.permission;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.world.ChunkTemplate;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.app.repository.IslandStore;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TriStateBitSet;
import org.bukkit.Material;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;
import static org.junit.jupiter.api.Assertions.*;

final class PolicyAndClassifierTest {
    @TempDir Path folder;

    private static final GameModeProfile MULTI_WORLD_PROFILE = new GameModeProfile() {
        @Override public String id() { return "skyblock"; }
        @Override public Grid grid() { return new Grid(32, 3, 25, 80); }
        @Override public List<Dimension> dimensions() { return List.of(); }
        @Override public List<Blueprint> blueprints() { return List.of(); }
        @Override public CompletableFuture<ChunkTemplate> template(String id, World.Environment env) { throw new AssertionError(); }
        @Override public CompletableFuture<ChunkTemplate> customIslandTemplate(World.Environment env) { throw new AssertionError(); }
    };

    @Test
    void standbyValidatesWithoutReservingIdsAndUsesLatestPolicyOnActivation() {
        var flags = PermissionFixture.create();
        try (var io = new BackgroundIoExecutor("standby", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("standby.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            for (String parent : List.of("build", "interact")) {
                var config = PermissionPolicyConfig.parse(YamlLoader.parseString(
                        "custom-flags: {standby_flag: {parent: " + parent + "}}"), new ConfigDiagnostics());
                var files = new IslandPermissions.PolicyFiles(config, ProtectionRuleConfig.standard());
                var candidate = db.read(s -> flags.preparePolicy(files, schema, s));
                flags.stageStartupPolicy(candidate.files());
                assertSame(files, candidate.files());
                assertNull(flags.currentState());
                assertNull(db.read(s -> s.queryOne("SELECT id FROM " + schema.permissions,
                        com.aether.core.db.SqlSession.ParamBinder.NONE, r -> r.getInt(1))));
            }
            flags.registerIsland("sky_bank:spend", "manage", true, false);
            db.writeTransactionVoid(s -> flags.persist(schema, s));
            assertSame(flags.requireFlag("place"), flags.policy("sky_islands").classifier().fixed(ActionTargetClassifier.Key.PLACE).primary());
            assertEquals("interact", flags.requireFlag("standby_flag").parentKey());
            assertTrue(flags.requireFlag("sky_bank:spend").membersOnly());
        }
    }

    @Test
    void customTemplateOnlyGrantsRegisteredAddonFlagsToMembers() {
        var diag = new ConfigDiagnostics();
        var config = PermissionPolicyConfig.parse(YamlLoader.parseString("""
                global:
                  initial-templates:
                    coop: {priority: 10}
                    member: {priority: 100}
                    manager: {priority: 500}
                    project:
                      priority: 125
                      addon-flags: {"sky_bank:spend": ALLOW, "other:cost": ALLOW}
                """), diag);
        diag.throwIfErrors("permissions.yml");
        var flags = PermissionFixture.create();
        flags.registerIsland("sky_bank:spend", "", true, false);
        flags.stageStartupPolicy(new IslandPermissions.PolicyFiles(config, ProtectionRuleConfig.standard()));
        try (var io = new BackgroundIoExecutor("custom-template", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("custom.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            db.writeTransactionVoid(s -> flags.persist(schema, s));
        }
        assertNull(flags.flag("other:cost"));
        var data = new IslandData(new Island(UUID.randomUUID(), UUID.randomUUID(), "test",
                new Island.Area(0, 0, 32, 3, 25, 80), "classic", 1), IslandStatus.ACTIVE, 0, "test", 0);
        flags.initialize(data, List.of("sky_islands"));
        var member = UUID.randomUUID();
        var temporary = UUID.randomUUID();
        data.members().put(member, new IslandData.Member("project", TriStateBitSet.EMPTY));
        data.coops().put(temporary, new IslandData.Coop(Long.MAX_VALUE, false, "project", UUID.randomUUID(), 1L, false, false));
        var access = new IslandAccessSnapshot(data, flags.requireLive());
        assertTrue(access.allowedIsland(member, "sky_bank:spend"));
        assertFalse(access.allowedIsland(temporary, "sky_bank:spend"));
    }

    @Test
    void optionalTemplateFlagsMustBelongToAnAddonAndBeUnambiguous() {
        for (String key : List.of("build", "broken:", "sky_bank:spend")) {
            var diag = new ConfigDiagnostics();
            var input = YamlLoader.parseString("""
                    global:
                      initial-templates:
                        coop: {priority: 10}
                        member: {priority: 100}
                        manager:
                          priority: 500
                          allow: ["sky_bank:spend"]
                          addon-flags: {"%s": DENY}
                    """.formatted(key));
            assertNull(PermissionPolicyConfig.parse(input, diag), key);
            assertTrue(diag.hasErrors(), key);
        }
    }

    @Test
    void bundledPermissionsAndProtectionResourcesParseAndValidate() {
        Path resources = Path.of("src/main/resources");
        var pDiag = new ConfigDiagnostics();
        var policy = PermissionPolicyConfig.parse(YamlLoader.loadFile(resources.resolve("permissions.yml")), pDiag);
        pDiag.throwIfErrors("permissions.yml");
        assertNotNull(policy);
        assertTrue(policy.worlds().containsKey("sky_islands"));
        assertTrue(policy.worlds().containsKey("sky_nether"));
        assertTrue(policy.worlds().containsKey("sky_end"));

        var rDiag = new ConfigDiagnostics();
        var prot = ProtectionRuleConfig.parse(YamlLoader.loadFile(resources.resolve("protection.yml")), rDiag);
        rDiag.throwIfErrors("protection.yml");
        assertNotNull(prot);
        assertEquals(ProtectionRuleConfig.standard(), prot);
        assertEquals(PermissionPolicyConfig.defaults(), policy);

        var flags = PermissionFixture.create();
        flags.stageStartupPolicy(new IslandPermissions.PolicyFiles(policy, ProtectionRuleConfig.standard()));
        assertNull(flags.currentState());
        try (var io = new BackgroundIoExecutor("res-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("res.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            db.writeTransactionVoid(s -> flags.persist(schema, s));
        }
        assertNull(flags.flag("sky_bank:spend"));
        for (String world : flags.requireLive().dimensions()) {
            assertEquals(Set.of("private", "tour", "guest", "market", "friends"),
                    flags.worldPolicy(world).seed().presets().keySet());
        }
        var classifier = flags.policy("sky_islands").classifier();
        assertEquals("spawner", classifier.classifyBreak(Material.SPAWNER, null).primary().key());
        assertEquals("beacon", classifier.classifyBreak(Material.BEACON, null).primary().key());
        assertEquals("hopper", classifier.classifyBreak(Material.HOPPER, null).primary().key());
        assertEquals("break", classifier.classifyBreak(Material.STONE, null).primary().key());
        assertEquals("container", classifier.classifyInteractMaterial(Material.CHEST).primary().key());
        assertEquals("ender_chest", classifier.classifyInteractMaterial(Material.ENDER_CHEST).primary().key());
        assertEquals("door", classifier.classifyInteractMaterial(Material.OAK_DOOR).primary().key());
        assertEquals("sign", classifier.classifyInteractMaterial(Material.OAK_SIGN).primary().key());
        assertEquals("trample", classifier.classifyPhysical(Material.FARMLAND, null).rule().key());
        assertEquals("farmland", classifier.classifyPhysical(Material.FARMLAND, null).primary().key());
    }

    @Test
    void perWorldServerTemplatesForcedExposureDefaultsAndIslandPersistenceWorkTogether() {
        String yaml = """
                custom-flags:
                  custom_machines:
                    parent: build
                    domain: world
                    members-only: false
                    member-default: true
                    labels:
                      zh_cn: "CustomMachineZH"
                      en_us: "Custom machines"
                global:
                  forced:
                    explosion: DENY
                  defaults:
                    visitor_keep: ALLOW
                  exposure:
                    explosion:
                      mode: HIDDEN
                    fire:
                      mode: READONLY
                    spawner:
                      mode: EDITABLE
                      scopes: [template]
                  initial-templates:
                    coop:
                      priority: 10
                      allow: [build, interact, entities, items, travel]
                      deny: [spawner, beacon, hopper, sethome, fly]
                    member:
                      priority: 100
                      allow: [build, interact, entities, items, travel, sethome]
                      deny: [spawner, beacon, hopper]
                    manager:
                      priority: 500
                      allow: [build, interact, entities, items, travel, sethome, team, settings]
                      deny: [spawner, beacon, hopper]
                  initial-rules: [pistons, water_flow, spawn, visitor_safe, visitor_keep]
                  default-preset: private
                  presets:
                    private:
                      icon: IRON_DOOR
                      locked: true
                      allow: []
                    tour:
                      icon: OAK_DOOR
                      locked: false
                      allow: [door, button]
                worlds:
                  sky_islands:
                    extends: global
                    display-name:
                      en_us: "Overworld"
                  sky_nether:
                    extends: global
                    display-name:
                      en_us: "Nether"
                    forced:
                      fly: DENY
                      explosion: DENY
                    defaults:
                      pvp: ALLOW
                    default-preset: arena
                    presets:
                      private:
                        icon: IRON_DOOR
                        locked: true
                        allow: []
                      arena:
                        icon: DIAMOND_SWORD
                        locked: false
                        allow: [door, button]
                """;
        var diag = new ConfigDiagnostics();
        var policy = PermissionPolicyConfig.parse(YamlLoader.parseString(yaml), diag);
        diag.throwIfErrors("policy");
        assertNotNull(policy);

        var flags = PermissionFixture.create();
        flags.stageStartupPolicy(new IslandPermissions.PolicyFiles(policy, ProtectionRuleConfig.standard()));
        try (var io = new BackgroundIoExecutor("world-policy-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("worlds.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var store = new IslandStore(schema, MULTI_WORLD_PROFILE);
            UUID owner = UUID.randomUUID();
            UUID member = UUID.randomUUID();
            UUID visitor = UUID.randomUUID();
            UUID islandId = db.writeTransaction(s -> {
                store.init(s);
                flags.persist(schema, s);
                return store.reserve(s, store.candidate(s, 1), owner, "Multi", "classic", flags,
                        List.of("sky_islands", "sky_nether", "sky_end"));
            });
            IslandData created = db.read(s -> store.load(s, islandId));
            assertNotNull(created);
            IslandData active = created.copy();
            active.transition(IslandStatus.ACTIVE);
            active.members().put(member, new IslandData.Member("member", TriStateBitSet.EMPTY));
            db.writeTransactionVoid(s -> store.update(s, created, active));

            // 1A: Server per-world policy differences & exact/fallback locale resolution
            assertEquals("Overworld", flags.worldPolicy("sky_islands").displayNames().get("en_us"));
            assertNull(flags.worldPolicy("sky_islands").displayNames().get("zh_cn"));
            assertEquals("Nether", flags.worldPolicy("sky_nether").displayNames().get("en_us"));
            assertTrue(flags.lockedIn(active, "sky_islands"));
            assertFalse(flags.lockedIn(active, "sky_nether")); // nether defaulted to 'arena'
            assertTrue(flags.allowed(active, "sky_islands", owner, "fly"));
            assertFalse(flags.allowedAt(active, owner, "fly", "sky_islands", "sky_nether"));
            assertFalse(flags.allowedAt(active, owner, "fly", "sky_nether", "sky_islands"));
            assertTrue(flags.allowedAt(active, owner, "fly", "sky_islands", "sky_islands"));
            assertTrue(flags.allowedAt(active, owner, "invite", null, "sky_nether"));
            assertFalse(flags.allowedAt(active, owner, "unknown", "sky_islands", "sky_nether"));
            assertFalse(flags.allowed(active, "sky_nether", owner, "fly")); // forced DENY blocks even owner!
            assertFalse(flags.policy("sky_islands").rule(ActionTargetClassifier.Key.PVP).allows(active.world("sky_islands").rules()));
            assertTrue(flags.policy("sky_nether").rule(ActionTargetClassifier.Key.PVP).allows(active.world("sky_nether").rules())); // nether default pvp = ALLOW
            assertTrue(flags.allowed(active, "sky_islands", member, "custom_machines"));
            assertEquals("Custom machines", flags.customLabels("custom_machines").get("en_us"));
            assertNull(flags.customLabels("custom_machines").get("fr_fr"));

            // Exposure controls
            var mainPolicy = flags.policy("sky_islands");
            assertFalse(mainPolicy.visible(TargetScope.RULE, flags.requireFlag("explosion")));
            assertTrue(mainPolicy.visible(TargetScope.RULE, flags.requireFlag("fire")));
            assertTrue(mainPolicy.readOnly(TargetScope.RULE, flags.requireFlag("fire")));
            assertFalse(mainPolicy.editable(TargetScope.RULE, flags.requireFlag("fire")));
            assertTrue(mainPolicy.editable(TargetScope.TEMPLATE, flags.requireFlag("spawner")));
            assertFalse(mainPolicy.editable(TargetScope.MEMBER, flags.requireFlag("spawner")));
            assertFalse(mainPolicy.editable(TargetScope.VISITOR, flags.requireFlag("spawner")));
            assertEquals("server", PermissionScope.of(flags, active, "sky_nether", "member").explain(flags.requireFlag("fly")).source());

            // 1B: Independent per-world island edits persisted to DB
            IslandData edited = active.copy();
            PermissionScope.of(flags, edited, "sky_nether", "member").withFlag(flags.requireFlag("break"), DENY).store(edited);
            PermissionScope.of(flags, edited, "sky_nether", "member").withFlag(flags.requireFlag("invite"), ALLOW).store(edited);
            var personal = PermissionScope.of(flags, edited, "sky_nether", member.toString());
            assertThrows(com.aether.sky.api.SkyProblem.class, () -> personal.withFlag(flags.requireFlag("spawner"), ALLOW).store(edited));
            personal.withFlag(flags.requireFlag("hopper"), ALLOW).store(edited);
            flags.preset(edited, "sky_islands", "tour");
            db.writeTransactionVoid(s -> store.update(s, active, edited));

            IslandData reloaded = db.read(s -> store.load(s, islandId));
            assertNotNull(reloaded);
            assertTrue(flags.allowed(reloaded, "sky_islands", member, "break"));
            assertFalse(flags.allowed(reloaded, "sky_nether", member, "break"));
            // ISLAND-domain flag 'invite' applies across ALL worlds (no cross-world bypass!)
            assertTrue(flags.allowedIsland(reloaded, member, "invite"));
            assertTrue(flags.allowed(reloaded, "sky_islands", member, "invite"));
            assertTrue(flags.allowed(reloaded, "sky_nether", member, "invite"));
            // Member personal override in sky_nether does not leak to sky_islands
            assertTrue(flags.allowed(reloaded, "sky_nether", member, "hopper"));
            assertFalse(flags.allowed(reloaded, "sky_islands", member, "hopper"));
            // Visitor open in both sky_islands ('tour') and sky_nether ('arena')
            assertTrue(flags.allowed(reloaded, "sky_islands", visitor, "door"));
            assertTrue(flags.allowed(reloaded, "sky_nether", visitor, "door"));

            var all = new java.util.ArrayList<IslandData>();
            db.readSnapshot(s -> {
                store.scanActive(s, 100, (row, _) -> all.add(row));
                return null;
            });
            IslandData bulk = all.getFirst();
            assertEquals(islandId, bulk.id());
            assertNotNull(bulk);
            assertTrue(flags.allowed(bulk, "sky_islands", member, "break"));
            assertFalse(flags.allowed(bulk, "sky_nether", member, "break"));
            assertTrue(flags.allowed(bulk, "sky_nether", member, "hopper"));
            assertFalse(flags.allowed(bulk, "sky_islands", member, "hopper"));

            // Template rename & member cleanup cascade across all worlds
            IslandData renamed = reloaded.copy();
            var bits = TriStateBitSet.EMPTY.with(flags.id("spawner"), ALLOW);
            renamed.putTemplate("miner", new PermissionTemplate("excavator", 120, TriStateBitSet.EMPTY,
                    java.util.Map.of("sky_nether", bits)));
            assertEquals("excavator", renamed.requireTemplate("miner").name());
            assertEquals(bits, renamed.requireTemplate("miner").world("sky_nether"));
            renamed.removeMember(member);
            assertFalse(renamed.world("sky_nether").members().containsKey(member));
        }
    }

    @Test
    void worldWithoutExtendsStillInheritsGlobalPolicyAndReloadReplacesCustomFlagsCleanly() {
        String initialYaml = """
                custom-flags:
                  alpha_flag:
                    parent: build
                    domain: world
                    member-default: true
                    labels:
                      en_us: "Alpha"
                global:
                  forced:
                    explosion: DENY
                  defaults:
                    visitor_keep: ALLOW
                  exposure:
                    fire:
                      mode: READONLY
                worlds:
                  custom_dim:
                    defaults:
                      pvp: ALLOW
                """;
        var d1 = new ConfigDiagnostics();
        var p1 = PermissionPolicyConfig.parse(YamlLoader.parseString(initialYaml), d1);
        d1.throwIfErrors("p1");
        assertNotNull(p1);

        String reloadYaml = """
                custom-flags:
                  beta_flag:
                    parent: build
                    domain: world
                    labels:
                      en_us: "Beta"
                global:
                  forced:
                    explosion: DENY
                """;
        var d2 = new ConfigDiagnostics();
        var p2 = PermissionPolicyConfig.parse(YamlLoader.parseString(reloadYaml), d2);
        d2.throwIfErrors("p2");
        assertNotNull(p2);

        var flags = PermissionFixture.create();
        flags.stageStartupPolicy(new IslandPermissions.PolicyFiles(p1, ProtectionRuleConfig.standard()));
        try (var io = new BackgroundIoExecutor("reload-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("reload.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            db.writeTransactionVoid(s -> flags.persist(schema, s));

            // custom_dim omitted 'extends: global' yet MUST inherit global forced/defaults/exposure!
            assertEquals(DENY, flags.worldPolicy("custom_dim").forced().value(flags.id("explosion")));
            assertEquals(ALLOW, flags.worldPolicy("custom_dim").defaults().value(flags.id("visitor_keep")));
            assertEquals(ALLOW, flags.worldPolicy("custom_dim").defaults().value(flags.id("pvp")));
            assertTrue(flags.policy("custom_dim").readOnly(TargetScope.RULE, flags.requireFlag("fire")));
            assertNotNull(flags.flag("alpha_flag"));
            assertEquals("Alpha", flags.customLabels("alpha_flag").get("en_us"));

            // Atomic 2-phase reload replaces alpha_flag with beta_flag cleanly
            var candidate = db.read(s -> flags.preparePolicy(new IslandPermissions.PolicyFiles(p2, ProtectionRuleConfig.standard()), schema, s));
            assertTrue(candidate.flags().containsKey("beta_flag"));
            assertFalse(candidate.flags().containsKey("alpha_flag"));
            flags.stageStartupPolicy(candidate.files());
            db.writeTransactionVoid(s -> flags.persist(schema, s));
            assertNotNull(flags.flag("beta_flag"));
            assertNull(flags.flag("alpha_flag"));
            assertNull(flags.customLabels("alpha_flag").get("en_us"));
            assertEquals("Beta", flags.customLabels("beta_flag").get("en_us"));
        }
    }

    @Test
    void invalidPolicyCannotAllocateIdsOrReplaceBuiltinDomains() {
        var flags = PermissionFixture.create();
        try (var io = new BackgroundIoExecutor("reject", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("reject.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            db.writeTransactionVoid(s -> flags.persist(schema, s));
            var original = flags.currentState();
            for (var declaration : List.of("settings: {parent: manage, domain: WORLD}",
                    "child: {parent: build, domain: ISLAND}", "child: {parent: child}",
                    "child: {parent: other}, other: {parent: child}", "nested: {parent: fly}")) {
                var cfg = PermissionPolicyConfig.parse(YamlLoader.parseString("custom-flags: {" + declaration + "}"), new ConfigDiagnostics());
                assertThrows(IllegalArgumentException.class,
                        () -> db.read(s -> flags.preparePolicy(new IslandPermissions.PolicyFiles(cfg, ProtectionRuleConfig.standard()), schema, s)));
            }
            var cfg = PermissionPolicyConfig.parse(YamlLoader.parseString("custom-flags: {new_flag: {parent: build}}"),
                    new ConfigDiagnostics());
            var invalid = ProtectionRuleConfig.parse(YamlLoader.parseString("defaults: {place: missing}"), new ConfigDiagnostics());
            assertThrows(IllegalArgumentException.class, () -> db.writeTransaction(s -> flags.preparePolicy(new IslandPermissions.PolicyFiles(cfg, invalid), schema, s)));
            assertNull(db.read(s -> s.queryOne("SELECT id FROM " + schema.permissions + " WHERE key_str='new_flag'",
                    com.aether.core.db.SqlSession.ParamBinder.NONE, r -> r.getInt(1))));
            assertSame(original, flags.currentState());
            var fixed = PermissionPolicyConfig.parse(YamlLoader.parseString("custom-flags: {new_flag: {parent: interact}}"),
                    new ConfigDiagnostics());
            var valid = db.read(s -> flags.preparePolicy(new IslandPermissions.PolicyFiles(fixed, ProtectionRuleConfig.standard()), schema, s));
            assertEquals("interact", valid.flags().get("new_flag").parentKey());
            var islandOnly = PermissionPolicyConfig.parse(YamlLoader.parseString(
                    "custom-flags: {custom_admin: {parent: manage, domain: ISLAND}}"), new ConfigDiagnostics());
            var islandState = db.read(s -> flags.preparePolicy(new IslandPermissions.PolicyFiles(islandOnly, ProtectionRuleConfig.standard()), schema, s));
            db.writeTransactionVoid(s -> FlagRegistry.persistIds(schema, s, islandState));
            flags.stageStartupPolicy(islandState.files());
            db.writeTransactionVoid(s -> flags.persist(schema, s));
            assertFalse(flags.isWorldScoped("custom_admin"));
            assertNotNull(flags.flag("custom_admin"));
            var worldOnly = PermissionPolicyConfig.parse(YamlLoader.parseString(
                    "custom-flags: {custom_admin: {parent: manage, domain: WORLD}}"), new ConfigDiagnostics());
            assertThrows(IllegalStateException.class,
                    () -> db.read(s -> flags.preparePolicy(new IslandPermissions.PolicyFiles(worldOnly, ProtectionRuleConfig.standard()), schema, s)));
            var wrongRule = ProtectionRuleConfig.parse(YamlLoader.parseString(
                    "physical: [{targets: [FARMLAND], permission: farmland, rule: build}]"), new ConfigDiagnostics());
            assertThrows(IllegalArgumentException.class, () -> db.read(s -> flags.preparePolicy(new IslandPermissions.PolicyFiles(cfg, wrongRule), schema, s)));
        }
    }

    @Test
    void physicalTargetsSelectTheirPermissionAndEnvironmentTogether() {
        var config = ProtectionRuleConfig.parse(YamlLoader.parseString("""
                physical:
                  - {targets: [STONE], permission: spawner}
                  - {targets: ["block:craftengine:pack:safe"], permission: door}
                  - {targets: ["block:craftengine:pack:*"], permission: button, rule: trample}
                  - {targets: [FARMLAND], permission: farmland, rule: trample}
                """), new ConfigDiagnostics());
        var classifier = ActionTargetClassifier.compile(config, builtinFlags(folder));
        assertTrue(classifier.customPhysical());
        assertFalse(classifier.customBreak());
        assertEquals("spawner", classifier.classifyPhysical(Material.STONE, "craftengine:pack:safe").primary().key());
        var custom = classifier.classifyPhysical(Material.DIRT, "craftengine:pack:custom");
        assertEquals("button", custom.primary().key());
        assertEquals("trample", custom.rule().key());
        var exact = classifier.classifyPhysical(Material.FARMLAND, "craftengine:pack:safe");
        assertEquals("door", exact.primary().key());
        assertNull(exact.rule());
        assertEquals("trample", classifier.classifyPhysical(Material.FARMLAND, "another:id").rule().key());
    }

    @Test
    void customProtectionRulesGlobDiagnosticsAndContainerRulesWork() {
        String yaml = """
                defaults:
                  break: break
                  place: place
                  interact-block: interact
                  physical: button
                  interact-entity: interact
                  damage-entity: damage_passive
                  open-container: container
                  custom-block-place: [place, custom]
                  custom-block-break: [break, custom]
                  custom-block-interact: custom
                  furniture-place: [place, furniture]
                  furniture-break: [break, furniture]
                  furniture-interact: furniture
                place:
                  - targets: [OAK_DOOR]
                    permission: door
                break:
                  - targets: ["block:craftengine:pack:machine_*"]
                    permission: spawner
                  - targets: ["block:craftengine:pack:machine_crusher"]
                    permission: container
                  - targets: ["block:craftengine:pack:vault"]
                    permission: container
                  - targets: ["OAK_*DOOR", "*_COPPER_*", OBSIDIAN]
                    permission: beacon
                interact-block:
                  - targets: ["block:craftengine:pack:vault"]
                    permission: container
                  - targets: [ENDER_CHEST]
                    permission: interact
                open-container:
                  - targets: [BARREL]
                    permission: custom
                """;
        var diag = new ConfigDiagnostics();
        var cfg = ProtectionRuleConfig.parse(YamlLoader.parseString(yaml), diag);
        diag.throwIfErrors("prot");
        assertNotNull(cfg);

        var builtins = builtinFlags(folder);
        var classifier = ActionTargetClassifier.compile(cfg, builtins);
        assertTrue(classifier.customBreak());
        assertTrue(classifier.customInteract());
        assertFalse(classifier.customPlace());
        assertFalse(classifier.customPhysical());
        assertEquals("place", classifier.classifyPlace(Material.AIR, null).primary().key());
        assertEquals("door", classifier.classifyPlace(Material.OAK_DOOR, null).primary().key());
        assertEquals("beacon", classifier.classifyBreak(Material.OBSIDIAN, null).primary().key());
        assertEquals("beacon", classifier.classifyBreak(Material.OAK_DOOR, null).primary().key());
        assertEquals("beacon", classifier.classifyBreak(Material.OAK_TRAPDOOR, null).primary().key());
        assertEquals("beacon", classifier.classifyBreak(Material.WAXED_COPPER_BULB, null).primary().key());
        assertEquals("interact", classifier.classifyInteractMaterial(Material.ENDER_CHEST).primary().key());
        assertEquals("spawner", classifier.classifyCustomBlockAction(
                ProtectionAction.CUSTOM_BLOCK_BREAK, "craftengine:pack:machine_crusher").primary().key());
        assertEquals("container", classifier.classifyCustomBlockAction(
                ProtectionAction.CUSTOM_BLOCK_BREAK, "craftengine:pack:vault").primary().key());
        assertEquals("container", classifier.classifyCustomBlockAction(
                ProtectionAction.CUSTOM_BLOCK_INTERACT, "craftengine:pack:vault").primary().key());
        assertEquals("break", classifier.classifyCustomBlockAction(
                ProtectionAction.CUSTOM_BLOCK_BREAK, "craftengine:pack:other_block").primary().key());
        assertEquals("custom", classifier.classifyCustomBlockAction(
                ProtectionAction.CUSTOM_BLOCK_BREAK, "craftengine:pack:other_block").secondary().key());

        // Non-physical rule: rejected during parse
        var nonPhysDiag = new ConfigDiagnostics();
        ProtectionRuleConfig.parse(YamlLoader.parseString("""
                break:
                  - targets: [STONE]
                    permission: break
                    rule: trample
                """), nonPhysDiag);
        assertTrue(nonPhysDiag.hasErrors());

        // Unknown material emits compile diagnostic error
        var unknownMatDiag = new ConfigDiagnostics();
        var badMatCfg = ProtectionRuleConfig.parse(YamlLoader.parseString("""
                break:
                  - targets: [NO_SUCH_BLOCK_MATERIAL]
                    permission: break
                """), unknownMatDiag);
        assertNotNull(badMatCfg);
        ActionTargetCompiler.compile(badMatCfg, builtins, unknownMatDiag);
        assertTrue(unknownMatDiag.hasErrors());

        // Invalid world key and preset ID emit policy diagnostic errors
        var badPolicyDiag = new ConfigDiagnostics();
        PermissionPolicyConfig.parse(YamlLoader.parseString("""
                worlds:
                  "Bad World!":
                    default-preset: private
                """), badPolicyDiag);
        assertTrue(badPolicyDiag.hasErrors());

        var badYaml = """
                break:
                  - targets: [STONE]
                    permission: nonexistent_flag_xyz
                """;
        var badDiag = new ConfigDiagnostics();
        var badCfg = ProtectionRuleConfig.parse(YamlLoader.parseString(badYaml), badDiag);
        assertNotNull(badCfg);
        assertThrows(IllegalArgumentException.class,
                () -> ActionTargetClassifier.compile(badCfg, builtins));
    }

    static java.util.Map<String, IslandPermissions.Flag> builtinFlags(Path folder) {
        var flags = PermissionFixture.create();
        try (var io = new BackgroundIoExecutor("classifier", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("bindings.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            return db.read(s -> flags.preparePolicy(new IslandPermissions.PolicyFiles(
                    PermissionPolicyConfig.defaults(), ProtectionRuleConfig.standard()), schema, s)).flags();
        }
    }
}
