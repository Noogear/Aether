package com.aether.pets.app;

import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import com.aether.engine.spatial.FlightSpace;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetAppearanceCompiler;
import com.aether.pets.app.appearance.PetTemplateLoader;
import com.aether.pets.app.appearance.SpeciesTraitCatalog;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.config.PetsCoreConfig;
import com.aether.pets.app.config.PetsRuntimeConfig;
import com.aether.pets.app.config.PetsVisualConfig;
import com.aether.engine.spatial.BoundedAStar3D;
import com.aether.engine.spatial.ObstacleAvoidance;
import com.aether.engine.spatial.SpringMover;
import com.aether.pets.app.navigation.PetNavigator;
import com.aether.pets.app.pet.PetEquipmentController;
import com.aether.pets.app.pet.PetNametagController;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherPetsPhase2Test {

    @Test
    void bundledPetTemplatesCapabilitiesAndAll34TraitsCompileCleanly(@TempDir Path tempDir) {
        PetsConfig cfg = PetsConfig.codec(tempDir).decodeOrThrow(
                YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/config.yml"))
        );
        ConfigDiagnostics diag = new ConfigDiagnostics();
        Map<String, YamlSection> files = new LinkedHashMap<>();
        files.put("mobs.yml", YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/pets/mobs.yml")));
        files.put("cosmetics.yml", YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/pets/cosmetics.yml")));
        PetTemplateLoader.PetCatalog catalog = PetTemplateLoader.compilePack(files, cfg, 1L, diag);
        assertEquals(0, diag.errorCount(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        assertEquals(19, catalog.definitions().size());
        for (String lang : List.of("en_us", "zh_cn")) {
            var entries = YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/lang/" + lang + "/messages.yml")).flattenStrings();
            for (var pet : catalog.definitions()) {
                var name = (TranslatableComponent) pet.displayName();
                assertEquals("aether.pets.names." + pet.id(), name.key());
                assertTrue(entries.containsKey("names." + pet.id()), pet.id());
            }
        }
        assertEquals(49, catalog.byId().values().stream().mapToInt(t -> t.idlePool().size()).sum());
        var custom = Map.of("skin.yml", YamlLoader.parseString("""
                pets:
                  special:
                    appearance: { type: 'test:look', entity: allay, eye-height: 1.25 }
                """));
        var alternate = PetTemplateLoader.compilePack(custom, cfg, 2L, new ConfigDiagnostics(),
                key -> (id, input) -> new PetDefinition.AppearanceSpec("mob", EntityType.FOX, false, Map.of()));
        assertEquals(EntityType.FOX, alternate.find("special").definition().appearance().entityType());
        assertEquals(1.25F, PetAppearanceCompiler.eyeHeightOf(alternate.find("special"), null));
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () ->
                PetTemplateLoader.compilePack(custom, cfg, 3L, new ConfigDiagnostics()));
        assertEquals(1L, catalog.revision());
        assertNotNull(catalog.find("allay"));
        assertNotNull(catalog.find("warden"));
        assertNotNull(catalog.find("zombie:baby"));
        assertEquals(PetTemplateLoader.AppearanceKind.ARMOR_STAND, catalog.find("alex").kind());
        assertEquals(PetTemplateLoader.AppearanceKind.PLAYER, catalog.find("mini_me").kind());
        assertEquals(PetTemplateLoader.AppearanceKind.ITEM_DISPLAY, catalog.find("floating_crystal").kind());

        // Capability table coverage
        assertEquals(EntityCapabilityTable.Archetype.FLYING, EntityCapabilityTable.archetype(EntityType.ALLAY));
        assertTrue(EntityCapabilityTable.supportsBaby(EntityType.ZOMBIE));
        assertTrue(EntityCapabilityTable.isPoseSupported(EntityType.WARDEN, Pose.ROARING));
        assertFalse(EntityCapabilityTable.isPoseSupported(EntityType.ARMOR_STAND, Pose.SITTING));
        assertTrue(EntityCapabilityTable.supportsItemDisplaySwap(EntityType.ITEM_DISPLAY));

        // All 37 traits compose cleanly into EntityStatePatch.CompileRequest
        SpeciesTraitCatalog.PetTrait[] traits = SpeciesTraitCatalog.PetTrait.values();
        assertEquals(37, traits.length);
        for (SpeciesTraitCatalog.PetTrait trait : traits) {
            EntityType supported = SpeciesTraitCatalog.allowedEntities(trait).iterator().next();
            EntityStatePatch.Builder b = EntityStatePatch.builder(supported);
            SpeciesTraitCatalog.applyTrait(b, trait);
            assertNotNull(b.toRequest());
            assertEquals(trait, SpeciesTraitCatalog.lookup(trait.key()));
        }

        // Base builder compiles request cleanly for mob template
        assertNotNull(PetAppearanceCompiler.buildBaseBuilder(catalog.find("zombie:baby")).toRequest());
    }

    @Test
    void navigationSpringAvoidanceAStarAndHeadMountWork() {
        // Spring convergence and bobbing suppression
        SpringMover spring = new SpringMover(0.0D, 64.0D, 0.0D, 26.0D, 9.8D, 11.0D, 0.14D, 0.12D);
        double[] render = new double[3];
        for (int i = 0; i < 60; i++) {
            spring.step(5.0D, 64.0D, 0.0D, 0.0D, 0.0D, 0.0D, -90.0F, 0.0F);
        }
        assertEquals(5.0D, spring.x(), 0.25D);
        spring.computeRenderPosition(10L, 0, 0.0D, 0.0D, 0.0D, true, render);
        assertTrue(spring.bobbingFactor() < 1.0D);

        // Obstacle avoidance wall repulsion + line of sight
        ObstacleAvoidance.PassabilityGrid wallAtX1 = (x, y, z) -> x != 1;
        double[] force = new double[3];
        ObstacleAvoidance.computeAvoidanceForce(wallAtX1, 0.7D, 64.0D, 0.0D, 0.6D, 10.0D, force);
        assertTrue(force[0] < 0.0D, "Wall at +X should push pet toward -X");
        assertFalse(wallAtX1.isPassable(1, 64, 0));

        // Bounded 3D A* navigates around a solid single-column wall within 32-node budget
        ObstacleAvoidance.PassabilityGrid pillar = (x, y, z) -> !(x == 1 && z == 0 && y == 64);
        double[] path = new double[BoundedAStar3D.DEFAULT_MAX_NODES * 3];
        int waypoints = new BoundedAStar3D().findPath(pillar, 0.5D, 64.5D, 0.5D, 2.5D, 64.5D, 0.5D, 32, path);
        assertTrue(waypoints > 0);
        assertEquals(2.5D, path[(waypoints - 1) * 3], 0.01D);

        // PetNavigator hysteresis, shoulder follow, and long-distance teleport
        PetNavigator nav = new PetNavigator(
                1.5D, 65.62D, 0.0D, PetsRuntimeConfig.MovementConfig.DEFAULT, false, new BoundedAStar3D()
        );
        PetNavigator.NavStepResult step = new PetNavigator.NavStepResult();
        nav.step(1L, 0, 1, 0.0D, 65.62D, 0.0D, 0.0F, false, 0.0D, 0.0D, 0.0D, step);
        assertFalse(step.teleported);
        assertFalse(nav.isShoulderFollow());

        nav.step(2L, 0, 1, 100.0D, 65.62D, 0.0D, 0.0F, false, 0.0D, 0.0D, 0.0D, step);
        assertFalse(step.teleported, "Unknown destinations must be sampled before teleport");
        nav.publish(com.aether.engine.spatial.FlightSpace.empty(nav.sample(2, java.util.UUID.randomUUID(), 0.6, 0.8)), 2);
        nav.step(3L, 0, 1, 100.0D, 65.62D, 0.0D, 0.0F, false, 0.0D, 0.0D, 0.0D, step);
        assertTrue(step.teleported);

        nav.setShoulderFollow(true);
        assertTrue(nav.isShoulderFollow());
        nav.step(4L, 0, 1, 100.0D, 65.62D, 0.0D, 45.0F, false, 0.0D, 0.0D, 0.0D, step);
        assertFalse(step.teleported);
    }

    @Test
    void nametagBackgroundScaleAndEquipmentSlotParsingWork() {
        assertEquals(0, PetNametagController.parseBackgroundArgb("transparent"));
        assertEquals(0xFF112233, PetNametagController.parseBackgroundArgb("#112233"));
        assertEquals(0x80112233, PetNametagController.parseBackgroundArgb("#80112233"));
        assertEquals(0.5F, PetNametagController.computeScale(0.1D, PetsVisualConfig.NametagScale.DEFAULT), 1e-4F);
        assertEquals(1.25F, PetNametagController.computeScale(1.0D, PetsVisualConfig.NametagScale.DEFAULT), 1e-4F);

        for (String token : EntityCapabilityTable.SLOT_NAMES) {
            assertNotNull(EntityCapabilityTable.parseEquipmentSlot(token), token);
        }
        assertEquals(EquipmentSlot.HEAD, EntityCapabilityTable.parseEquipmentSlot("helmet"));
        assertEquals(EquipmentSlot.HAND, EntityCapabilityTable.parseEquipmentSlot("main-hand"));
        assertEquals(EquipmentSlot.OFF_HAND, EntityCapabilityTable.parseEquipmentSlot("offhand"));
        assertEquals(EquipmentSlot.SADDLE, EntityCapabilityTable.parseEquipmentSlot("saddle"));
    }

    @Test
    void inheritanceAndMovementOverridesWork(@TempDir Path tempDir) {
        PetsConfig cfg = PetsConfig.codec(tempDir).decodeOrThrow(
                YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/config.yml"))
        );
        ConfigDiagnostics diag = new ConfigDiagnostics();
        Map<String, YamlSection> pack = new LinkedHashMap<>();
        pack.put("base.yml", YamlLoader.parseString("""
                pets:
                  base_flyer:
                    abstract: true
                    appearance:
                      entity: allay
                      scale: 0.9
                    movement:
                      comfort-radius: 4.5
                      shoulder-offset:
                        x: 1.25
                """));
        pack.put("children.yml", YamlLoader.parseString("""
                pets:
                  frost_flyer:
                    extends: base_flyer
                    display-name: '<aqua>Frost</aqua>'
                """));
        PetTemplateLoader.PetCatalog catalog = PetTemplateLoader.compilePack(pack, cfg, 2L, diag);
        assertEquals(0, diag.errorCount(), diag::formatReport);
        assertEquals(1, catalog.definitions().size());
        PetDefinition child = catalog.find("frost_flyer").definition();
        assertEquals(EntityType.ALLAY, child.appearance().entityType());
        assertEquals(0.9D, child.visual().scale(), 1e-6D);
        // Inherits global Y/Z shoulder offset while keeping parent X override
        assertEquals(1.25D, child.visual().shoulderX(), 1e-6D);
        assertEquals(cfg.runtime().movement().shoulderOffset().y(), child.visual().shoulderY(), 1e-6D);
        assertEquals(cfg.runtime().movement().shoulderOffset().z(), child.visual().shoulderZ(), 1e-6D);
        assertEquals(4.5D, child.movement().comfortRadius(), 1e-6D);

        PetsRuntimeConfig.MovementConfig merged = cfg.runtime().movement().withOverrides(child.visual(), child.movement());
        assertEquals(4.5D, merged.radii().comfortRadius(), 1e-6D);
        assertEquals(1.25D, merged.shoulderOffset().x(), 1e-6D);

        // Circular inheritance fails cleanly with diagnostics
        ConfigDiagnostics cycleDiag = new ConfigDiagnostics();
        PetTemplateLoader.compilePack(Map.of("cycle.yml", YamlLoader.parseString("""
                pets:
                  alpha:
                    extends: beta
                    appearance: { entity: allay }
                  beta:
                    extends: alpha
                    appearance: { entity: allay }
                """)), cfg, 3L, cycleDiag);
        assertTrue(cycleDiag.errorCount() >= 1);
    }

    @Test
    void nametagSafetyValidationAndEquipmentMatcherCompilationWork() {
        PetDefinition def = new PetDefinition(
                "allay", MiniMessage.miniMessage().deserialize("<aqua>灵韵悦灵</aqua>"), "aetherpets.pet.allay",
                new PetDefinition.AppearanceSpec("mob", EntityType.ALLAY, false, Map.of()),
                new PetDefinition.VisualSpec(1.0D, 0.0D, 0.9D, 0.35D, -0.75D, null),
                new PetDefinition.BehaviorSpec(true, 0.8F, 0.9F, List.of(), null),
                PetDefinition.MovementOverride.NONE
        );

        // Default displayName renders parsed MiniMessage tags instead of raw tag text
        PetNametagController plainMode = new PetNametagController(PetsVisualConfig.NametagConfig.DEFAULT, false, false);
        Component defaultRendered = plainMode.renderComponent(def, "Owner", null, null);
        assertEquals("灵韵悦灵", SafeMiniMessage.plainText(defaultRendered));

        // Untrusted nickname with allowMiniMessage=false stays literal (no tag or legacy injection)
        plainMode.updateState("<red>hack</red> &a&lhi", true);
        Component literalNick = plainMode.renderComponent(def, "Owner", null, null);
        assertEquals("<red>hack</red> &a&lhi", SafeMiniMessage.plainText(literalNick));

        // Safe MiniMessage mode preserves colors while blocking dangerous click tags
        PetNametagController safeMm = new PetNametagController(PetsVisualConfig.NametagConfig.DEFAULT, false, true);
        safeMm.updateState("<green>Buddy</green><click:run_command:'/op me'>!</click>", true);
        Component safeRendered = safeMm.renderComponent(def, "Owner", null, null);
        assertEquals("Buddy<click:run_command:'/op me'>!</click>", SafeMiniMessage.plainText(safeRendered));

        // Nickname validation rejects too-short, too-long, section sign, regex mismatch, and blocked words
        PetsCoreConfig.NicknameConfig nickCfg = new PetsCoreConfig.NicknameConfig(
                2, 8, "^[a-zA-Z0-9 ]+$", List.of("badword"), 0, false
        );
        assertInstanceOf(PetNametagController.NicknameValidation.Valid.class, PetNametagController.validateNickname("Buddy", nickCfg));
        assertInstanceOf(PetNametagController.NicknameValidation.Invalid.class, PetNametagController.validateNickname("A", nickCfg));
        assertInstanceOf(PetNametagController.NicknameValidation.Invalid.class, PetNametagController.validateNickname("TooLongName", nickCfg));
        assertInstanceOf(PetNametagController.NicknameValidation.Invalid.class, PetNametagController.validateNickname("\u00A7aHi", nickCfg));
        assertInstanceOf(PetNametagController.NicknameValidation.Invalid.class, PetNametagController.validateNickname("Hi!!", nickCfg));
        assertInstanceOf(PetNametagController.NicknameValidation.Invalid.class, PetNametagController.validateNickname("BadWord", nickCfg));

        // ItemMatcher compilation handles vanilla materials, custom IDs, and custom unequip triggers
        PetsVisualConfig.EquipFilterConfig singleFilter = new PetsVisualConfig.EquipFilterConfig(
                PetsCoreConfig.FilterMode.WHITE_LIST, List.of("DIAMOND_HELMET"), false, false, false, "ce:pets:wand", true
        );
        PetEquipmentController.CompiledEquipFilter single = PetEquipmentController.compileFilter(singleFilter, null);
        assertEquals(new ItemMatcher.ByMaterial(Material.DIAMOND_HELMET), single.materialMatcher());
        assertEquals(new ItemMatcher.ByCustomItem("ce:pets:wand", null), single.unequipMatcher());

        PetsVisualConfig.EquipFilterConfig multiFilter = new PetsVisualConfig.EquipFilterConfig(
                PetsCoreConfig.FilterMode.BLACK_LIST, List.of("TNT", "ce:pets:crown"), false, false, false, "SHEARS", true
        );
        PetEquipmentController.CompiledEquipFilter multi = PetEquipmentController.compileFilter(multiFilter, null);
        ItemMatcher.AnyOf anyOf = assertInstanceOf(ItemMatcher.AnyOf.class, multi.materialMatcher());
        assertEquals(2, anyOf.children().size());
        assertEquals(new ItemMatcher.ByMaterial(Material.SHEARS), multi.unequipMatcher());
    }

    @Test
    void speciesTraitsIgnoreFalseFlagsAndValidateEntityVariants() {
        var allay = EntityStatePatch.builder(EntityType.ALLAY);
        SpeciesTraitCatalog.applyProperties(allay, EntityType.ALLAY, Map.of("allay_dancing", false));
        assertTrue(allay.toRequest().nbt().isEmpty());
        var wolf = EntityStatePatch.builder(EntityType.WOLF);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> SpeciesTraitCatalog.applyProperties(wolf, EntityType.WOLF, Map.of("fox-type", "SNOW")));
    }

    @Test
    void babyPreviewRequestsShareTheCatalogBatchEvenWithoutAPetDefinition() {
        var requests = new java.util.ArrayList<EntityStatePatch.CompileRequest>();
        requests.add(EntityStatePatch.builder(EntityType.ALLAY).toRequest());
        var empty = new PetTemplateLoader.PetCatalog(Map.of(), java.util.List.of(), 1L);
        PetAppearanceCompiler.prepareCatalog(requests, empty, org.junit.jupiter.api.Assertions::fail);
        var cow = requests.stream().filter(r -> r.entityType() == EntityType.COW).findFirst().orElseThrow();
        assertEquals(true, cow.nbt().get("IsBaby"));
        assertEquals(EntityType.ALLAY, requests.getFirst().entityType());
        for (var type : EntityType.values()) {
            long models = requests.stream().skip(1).filter(r -> r.entityType() == type).count();
            assertEquals(EntityCapabilityTable.supportsBaby(type) ? 1L : 0L, models, type.name());
        }
    }
}
