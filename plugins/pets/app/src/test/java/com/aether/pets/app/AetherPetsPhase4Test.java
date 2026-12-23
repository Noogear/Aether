package com.aether.pets.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import com.aether.gameplay.common.CooldownStore;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetInteractionHandler;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.headless.PetCommandSupport;
import com.aether.pets.app.headless.PetEquipmentActions;
import com.aether.pets.app.headless.PetInteractionRouter;
import com.aether.pets.app.headless.PetPlaceholders;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherPetsPhase4Test {

    @Test
    void bundledViewsUseLivePlaceholdersZeroCallActionsAndCleanLangKeys() throws Exception {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        String petsRaw = readResource("/views/pets.yml");
        String settingsRaw = readResource("/views/pet_settings.yml");
        assertFalse(petsRaw.contains("call:"), "Built-in pets.yml must stay headless-first with zero call: actions");
        assertFalse(settingsRaw.contains("call:"), "Built-in pet_settings.yml must stay headless-first with zero call: actions");
        assertFalse(petsRaw.contains("glow:"), "views/pets.yml must use canonical 'glint:' shorthand");
        assertFalse(settingsRaw.contains("glow:"), "views/pet_settings.yml must use canonical 'glint:' shorthand");
        assertFalse(petsRaw.contains("{var.pet."), "pets.yml must use live %aetherpets_*% placeholders instead of stale {var.pet.*}");
        assertFalse(settingsRaw.contains("{var.pet."), "pet_settings.yml must use live %aetherpets_*% placeholders");
        assertTrue(petsRaw.contains("%aetherpets_random%"));
        assertTrue(petsRaw.contains("%aetherpets_enabled%"));
        assertTrue(petsRaw.contains("%aetherpets_nickname_raw%"));
        assertTrue(settingsRaw.contains("%aetherpets_nickname_raw%"));

        for (String langPath : List.of("/lang/zh_CN.yml", "/lang/en_US.yml")) {
            YamlSection lang = YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream(langPath));
            for (var entry : lang.flattenStrings().entrySet()) {
                if (entry.getKey().startsWith("ui.")) {
                    assertFalse(entry.getValue().contains("{"),
                            () -> langPath + " key '" + entry.getKey() + "' must not embed unexpanded {param} inside <lang:...>");
                }
            }
        }

        ViewTemplate petsTpl = ViewTemplates.parse(YamlLoader.parseString(petsRaw), diag);
        ViewTemplate settingsTpl = ViewTemplates.parse(YamlLoader.parseString(settingsRaw), diag);
        assertEquals(0, diag.errorCount(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        assertInstanceOf(ContainerTemplate.class, petsTpl);
        assertInstanceOf(DialogTemplate.class, settingsTpl);

        ViewCatalog catalog = new ViewCatalog("aetherpets");
        catalog.register("pets", petsTpl, req -> true);
        catalog.register("pet_settings", settingsTpl, req -> true);
        List<String> warnings = catalog.validateOpenTargets();
        assertTrue(warnings.isEmpty(), () -> "Unexpected view warnings: " + warnings);
    }

    @Test
    void all34PlaceholderRoutesResolveAndLocalize(@TempDir Path tempDir) {
        UUID ownerId = UUID.randomUUID();
        OfflinePlayer player = fakeOfflinePlayer(ownerId);
        PetDefinition allay = new PetDefinition("allay", "<aqua>小悦灵", "小悦灵", "aetherpets.pet.allay",
                new PetDefinition.AppearanceSpec("mob", EntityType.ALLAY, false, Map.of()),
                new PetDefinition.VisualSpec(1.0D, 0.0D, 0.0D, 0.0D, 0.0D, null),
                new PetDefinition.BehaviorSpec(true, 0.8F, 0.9F, List.of(), null),
                PetDefinition.MovementOverride.NONE);
        PetDefinition warden = new PetDefinition("warden", "<dark_aqua>监守者", "监守者", "aetherpets.pet.warden",
                new PetDefinition.AppearanceSpec("mob", EntityType.WARDEN, false, Map.of()),
                new PetDefinition.VisualSpec(1.0D, 0.0D, 0.0D, 0.0D, 0.0D, null),
                new PetDefinition.BehaviorSpec(true, 0.8F, 0.9F, List.of(), null),
                PetDefinition.MovementOverride.NONE);
        PetUserData data = new PetUserData(ownerId, "Alex", "allay",
                new PetUserData.Preferences(true, "Pebble", false, true, PetMode.PERCH_LEFT, true),
                Map.of(new PetUserData.Slot("allay", "helmet"), new PetUserData.Equipment("mock-b64", false, "diamond_helmet")));
        ActivePet active = fakeActivePet(ownerId, allay, "allay_dance");
        MessageCatalog messages = MessageCatalog.builder("pets-lang-test", tempDir.resolve("zh_CN.yml"))
                .defaultResource(() -> AetherPetsPlugin.class.getResourceAsStream("/lang/zh_CN.yml"))
                .build();
        PetPlaceholders.Source src = new StubPlaceholderSource(ownerId, data, Map.of("allay", allay, "warden", warden), active);

        try (PlaceholderService svc = new PlaceholderService()) {
            svc.registerNamespace(new PetPlaceholders(src, svc, messages).buildNamespace(), false);
            assertEquals("2", svc.resolve(player, "aetherpets", "total_count"));
            assertEquals("1", svc.resolve(player, "aetherpets", "active_count"));
            assertEquals("allay", svc.resolve(player, "aetherpets", "pet"));
            assertEquals("allay", svc.resolve(player, "aetherpets", "pet_id"));
            assertEquals("allay", svc.resolve(player, "aetherpets", "selected_pet"));
            assertEquals("小悦灵", svc.resolve(player, "aetherpets", "pet_name"));
            assertEquals("<aqua>小悦灵", svc.resolve(player, "aetherpets", "pet_display"));
            assertEquals("Pebble", svc.resolve(player, "aetherpets", "nickname"));
            assertEquals("Pebble", svc.resolve(player, "aetherpets", "nickname_raw"));
            assertEquals("true", svc.resolve(player, "aetherpets", "has_nickname"));
            assertEquals("1", svc.resolve(player, "aetherpets", "unlocked_count"));
            assertEquals("1", svc.resolve(player, "aetherpets", "locked_count"));
            assertEquals("allay_dance", svc.resolve(player, "aetherpets", "current_action"));
            assertEquals("悦灵舞", svc.resolve(player, "aetherpets", "current_action_name"));
            assertEquals("1", svc.resolve(player, "aetherpets", "equipped_count"));
            assertEquals("true", svc.resolve(player, "aetherpets", "enabled"));
            assertEquals("已开启", svc.resolve(player, "aetherpets", "enabled_status"));
            assertEquals("true", svc.resolve(player, "aetherpets", "active"));
            assertEquals("false", svc.resolve(player, "aetherpets", "nametag_visible"));
            assertEquals("隐藏", svc.resolve(player, "aetherpets", "nametag_status"));
            assertEquals("true", svc.resolve(player, "aetherpets", "random"));
            assertEquals("已开启", svc.resolve(player, "aetherpets", "random_status"));
            assertEquals("perch_left", svc.resolve(player, "aetherpets", "mode"));
            assertEquals("左肩栖息", svc.resolve(player, "aetherpets", "mode_display"));
            assertEquals("true", svc.resolve(player, "aetherpets", "hide_others"));
            assertEquals("true", svc.resolve(player, "aetherpets", "has_pet_allay"));
            assertEquals("false", svc.resolve(player, "aetherpets", "has_pet_warden"));
            assertEquals("true", svc.resolve(player, "aetherpets", "is_selected_allay"));
            assertEquals("false", svc.resolve(player, "aetherpets", "is_selected_warden"));
            assertEquals("小悦灵", svc.resolve(player, "aetherpets", "pet_name_allay"));
            assertEquals("<aqua>小悦灵", svc.resolve(player, "aetherpets", "pet_display_allay"));
            assertEquals("allay", svc.resolve(player, "aetherpets", "pet_entity_allay"));
            assertEquals("flying", svc.resolve(player, "aetherpets", "pet_archetype_allay"));
            assertEquals("diamond_helmet", svc.resolve(player, "aetherpets", "equipped_helmet"));
            assertEquals("diamond_helmet", svc.resolve(player, "aetherpets", "equipped_head"));
            assertEquals("", svc.resolve(player, "aetherpets", "equipped_bad"));
            assertEquals("true", svc.resolve(player, "aetherpets", "has_equipped_helmet"));
            assertEquals("false", svc.resolve(player, "aetherpets", "has_equipped_boots"));
            assertEquals("true", svc.resolve(player, "aetherpets", "can_action_allay_dance"));
            assertEquals("false", svc.resolve(player, "aetherpets", "can_action_warden_roar"));
        }
    }

    @Test
    void interactionClassificationCommandParsersAndCooldownDebounceWork() {
        assertEquals(PetInteractionHandler.Type.LEFT_CLICK,
                PetInteractionRouter.classifyClick(new VirtualInteraction(UUID.randomUUID(), 1, VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND, false)));
        assertEquals(PetInteractionHandler.Type.SNEAK_LEFT_CLICK,
                PetInteractionRouter.classifyClick(new VirtualInteraction(UUID.randomUUID(), 1, VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND, true)));
        assertEquals(PetInteractionHandler.Type.RIGHT_CLICK,
                PetInteractionRouter.classifyClick(new VirtualInteraction(UUID.randomUUID(), 1, VirtualInteraction.Kind.INTERACT, EquipmentSlot.HAND, false)));
        assertEquals(PetInteractionHandler.Type.SNEAK_RIGHT_CLICK,
                PetInteractionRouter.classifyClick(new VirtualInteraction(UUID.randomUUID(), 1, VirtualInteraction.Kind.INTERACT, EquipmentSlot.HAND, true)));

        assertEquals("helmet", PetEquipmentActions.canonicalSlotKey(EquipmentSlot.HEAD));
        assertEquals("main-hand", PetEquipmentActions.canonicalSlotKey(EquipmentSlot.HAND));
        assertEquals("chestplate", PetEquipmentActions.canonicalSlotKey(EquipmentSlot.CHEST));
        assertEquals(PetMode.PERCH_LEFT, PetMode.parse("perch_left"));

        assertEquals(Boolean.TRUE, PetCommandSupport.parseToggle("on", false));
        assertEquals(Boolean.FALSE, PetCommandSupport.parseToggle("off", true));
        assertEquals(Boolean.FALSE, PetCommandSupport.parseToggle("toggle", true));
        assertNull(PetCommandSupport.parseToggle("maybe", false));

        var wolf = PetCommandSupport.parseEntitySpec("wolf");
        assertNotNull(wolf);
        assertEquals(EntityType.WOLF, wolf.type());
        assertFalse(wolf.baby());
        var babyWolf = PetCommandSupport.parseEntitySpec("wolf:baby");
        assertNotNull(babyWolf);
        assertEquals(EntityType.WOLF, babyWolf.type());
        assertTrue(babyWolf.baby());
        var allay = PetCommandSupport.parseEntitySpec("minecraft:allay");
        assertNotNull(allay);
        assertEquals(EntityType.ALLAY, allay.type());
        assertNull(PetCommandSupport.parseEntitySpec("not_an_entity"));

        CooldownStore cooldowns = new CooldownStore(64);
        UUID actor = UUID.randomUUID();
        assertTrue(cooldowns.tryAcquire(actor, "aetherpets:interact_debounce", Duration.ofMillis(200L)));
        assertFalse(cooldowns.tryAcquire(actor, "aetherpets:interact_debounce", Duration.ofMillis(200L)));
    }

    private static String readResource(String path) throws Exception {
        return new String(AetherPetsPlugin.class.getResourceAsStream(path).readAllBytes(), StandardCharsets.UTF_8);
    }

    static OfflinePlayer fakeOfflinePlayer(UUID id) {
        return (OfflinePlayer) Proxy.newProxyInstance(
                OfflinePlayer.class.getClassLoader(), new Class<?>[]{OfflinePlayer.class},
                (proxy, method, args) -> "getUniqueId".equals(method.getName()) ? id : null
        );
    }

    static ActivePet fakeActivePet(UUID ownerId, PetDefinition def, String actionId) {
        return (ActivePet) Proxy.newProxyInstance(
                ActivePet.class.getClassLoader(), new Class<?>[]{ActivePet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "ownerUuid" -> ownerId;
                    case "definition" -> def;
                    case "mode" -> PetMode.PERCH_LEFT;
                    case "isActive" -> true;
                    case "currentActionId" -> actionId;
                    case "playAction" -> PetAction.Result.STARTED;
                    default -> null;
                }
        );
    }

    record StubPlaceholderSource(
            UUID ownerId, PetUserData data, Map<String, PetDefinition> defs, ActivePet active
    ) implements PetPlaceholders.Source {
        @Override public boolean placeholderApiEnabled() { return true; }
        @Override public int totalCount() { return defs.size(); }
        @Override public int activeCount() { return 1; }
        @Override public @Nullable PetUserData userData(UUID playerId) { return ownerId.equals(playerId) ? data : null; }
        @Override public @Nullable PetDefinition findDefinition(String petId) { return defs.get(petId); }
        @Override public int unlockedCount(@Nullable OfflinePlayer player) { return player != null && ownerId.equals(player.getUniqueId()) ? 1 : 0; }
        @Override public boolean hasPermission(@Nullable OfflinePlayer player, String permission) { return "aetherpets.pet.allay".equals(permission); }
        @Override public @Nullable ActivePet activePet(UUID playerId) { return ownerId.equals(playerId) ? active : null; }
        @Override public @Nullable String actionDescription(String actionId) { return "allay_dance".equals(actionId) ? "悦灵舞" : null; }
        @Override public boolean canAction(String actionId, EntityType entityType) { return "allay_dance".equals(actionId) && entityType == EntityType.ALLAY; }
    }
}
