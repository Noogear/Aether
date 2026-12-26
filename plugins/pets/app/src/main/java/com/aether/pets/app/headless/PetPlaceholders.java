package com.aether.pets.app.headless;

import com.aether.engine.text.SafeMiniMessage;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.Component;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.PlaceholderService;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.action.ActionDslCompiler;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.pet.PetEquipmentController;
import com.aether.pets.app.pet.PetManagerImpl;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Exports all 34 {@code aetherpets} placeholder routes via {@link PlaceholderService} and
 * {@link CompiledNamespace} with localized status/mode labels and zero direct PlaceholderAPI imports.
 */
public final class PetPlaceholders {

    /** Read-only data bridge enabling offline verification of all 34 placeholder routes. */
    public interface Source {
        boolean placeholderApiEnabled();
        int totalCount();
        int activeCount();
        @Nullable PetUserData userData(UUID playerId);
        @Nullable PetDefinition findDefinition(String petId);
        int unlockedCount(@Nullable OfflinePlayer player);
        boolean hasPermission(@Nullable OfflinePlayer player, String permission);
        @Nullable ActivePet activePet(UUID playerId);
        @Nullable Component actionDescription(String actionId);
        boolean canAction(String actionId, EntityType entityType);
    }

    private static final java.util.Map<String, String> MODE_KEYS = modeKeys();

    private static java.util.Map<String, String> modeKeys() {
        var keys = new java.util.HashMap<String, String>();
        for (var mode : com.aether.pets.api.PetMode.values()) keys.put(mode.id(), "mode." + mode.id());
        return java.util.Map.copyOf(keys);
    }

    private final Source source;
    private final PlaceholderService service;
    private final MessageBundle messages;

    public PetPlaceholders(PetManagerImpl manager, PlaceholderService service) {
        this(new ManagerSource(manager), service, manager.messages());
    }

    public PetPlaceholders(Source source, PlaceholderService service, MessageBundle messages) {
        this.source = source;
        this.service = service;
        this.messages = messages;
    }

    /** Registers the {@code aetherpets} namespace for internal views and optionally for external expansion and binds it to {@code scope}. */
    public ResourceScope.Registration register(ResourceScope scope) {
        return scope.own(service.registerNamespace(buildNamespace(), source.placeholderApiEnabled()));
    }

    /** Builds the immutable {@link CompiledNamespace} exposing all 34 global, player, and query routes. */
    public CompiledNamespace buildNamespace() {
        CompiledNamespace.Builder b = CompiledNamespace.builder("aetherpets")
                .author("Aether")
                .version("3.0");
        registerGlobalAndIdentityRoutes(b);
        registerFlagRoutes(b);
        registerPrefixRoutes(b);
        return b.build();
    }

    private void registerGlobalAndIdentityRoutes(CompiledNamespace.Builder b) {
        b.exact("total_count", ignored -> Integer.toString(source.totalCount()))
                .exact("active_count", ignored -> Integer.toString(source.activeCount()))
                .exact("pet", this::selectedPetId)
                .exact("pet_id", this::selectedPetId)
                .exact("selected_pet", this::selectedPetId)
                .exact("pet_name", p -> petDisplay(p, selectedDef(p), false))
                .exact("pet_display", p -> petDisplay(p, selectedDef(p), true))
                .exact("nickname", this::effectiveNickname)
                .exact("nickname_raw", this::rawNickname)
                .exact("has_nickname", p -> Boolean.toString(hasNickname(p)))
                .exact("unlocked_count", p -> Integer.toString(source.unlockedCount(p)))
                .exact("locked_count", p -> Integer.toString(Math.max(0, source.totalCount() - source.unlockedCount(p))))
                .exact("current_action", this::currentActionId)
                .exact("current_action_name", this::currentActionName)
                .exact("equipped_count", this::equippedCount);
    }

    private void registerFlagRoutes(CompiledNamespace.Builder b) {
        b.exact("enabled", p -> Boolean.toString(isFlag(p, PetUserData::enabled)))
                .exact("enabled_status", p -> plainLang(p, isFlag(p, PetUserData::enabled) ? "status.enabled" : "status.disabled"))
                .exact("active", p -> Boolean.toString(p != null && source.activePet(p.getUniqueId()) != null))
                .exact("nametag_visible", p -> Boolean.toString(isFlag(p, PetUserData::nicknameVisible)))
                .exact("nametag_status", p -> plainLang(p, isFlag(p, PetUserData::nicknameVisible) ? "status.shown" : "status.hidden"))
                .exact("random", p -> Boolean.toString(isFlag(p, PetUserData::randomOnRespawn)))
                .exact("random_status", p -> plainLang(p, isFlag(p, PetUserData::randomOnRespawn) ? "status.enabled" : "status.disabled"))
                .exact("mode", this::modeId)
                .exact("mode_display", this::modeDisplay)
                .exact("hide_others", p -> Boolean.toString(isFlag(p, PetUserData::hideOthers)));
    }

    private void registerPrefixRoutes(CompiledNamespace.Builder b) {
        for (var slot : org.bukkit.inventory.EquipmentSlot.values()) {
            String key = PetEquipmentActions.canonicalSlotKey(slot);
            b.exact("equipped_" + key, player -> material(player, key));
            b.exact("has_equipped_" + key, player -> Boolean.toString(!material(player, key).isEmpty()));
        }
        b.prefix("has_pet_", this::hasPet)
                .prefix("is_selected_", this::isSelected)
                .prefix("pet_name_", (p, id) -> petDisplay(p, source.findDefinition(id), false))
                .prefix("pet_display_", (p, id) -> petDisplay(p, source.findDefinition(id), true))
                .prefix("pet_entity_", (p, id) -> petEntity(id))
                .prefix("pet_archetype_", (p, id) -> petArchetype(id))
                .prefix("equipped_", this::equippedSlot)
                .prefix("has_equipped_", this::hasEquippedSlot)
                .prefix("can_action_", this::canAction);
    }

    private String plainLang(@Nullable OfflinePlayer player, String key) {
        return messages.text(player == null ? null : player.getPlayer(), key);
    }

    private boolean isFlag(@Nullable OfflinePlayer player, Predicate<PetUserData> pred) {
        PetUserData data = dataOf(player);
        return data != null && pred.test(data);
    }

    private String rawNickname(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        return data != null && data.nickname() != null ? data.nickname() : "";
    }

    private String modeId(@Nullable OfflinePlayer player) {
        if (player != null && source instanceof ManagerSource m) return m.manager().effectiveMode(player.getUniqueId()).id();
        PetUserData data = dataOf(player);
        var active = player == null ? null : source.activePet(player.getUniqueId());
        if (active != null) return active.mode().id();
        return data != null ? data.mode().id() : "";
    }

    private String modeDisplay(@Nullable OfflinePlayer player) {
        String mode = modeId(player);
        return mode.isEmpty() ? "" : plainLang(player, MODE_KEYS.get(mode));
    }

    private @Nullable PetUserData dataOf(@Nullable OfflinePlayer player) {
        return player != null ? source.userData(player.getUniqueId()) : null;
    }

    private @Nullable PetDefinition selectedDef(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        return data != null ? source.findDefinition(data.selectedPetId()) : null;
    }

    private String selectedPetId(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        return data != null ? data.selectedPetId() : "";
    }

    private static String petDisplay(@Nullable OfflinePlayer player, @Nullable PetDefinition def, boolean formatted) {
        if (def == null) return "";
        var name = MessageBundle.localized(player == null ? null : player.getPlayer(), def.displayName());
        return formatted ? MiniMessage.miniMessage().serialize(name) : SafeMiniMessage.plainText(name);
    }

    private boolean hasNickname(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        return data != null && data.nickname() != null;
    }

    private String effectiveNickname(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        if (data != null && data.nickname() != null) {
            return data.nickname();
        }
        return petDisplay(player, selectedDef(player), false);
    }

    private String currentActionId(@Nullable OfflinePlayer player) {
        if (player == null) {
            return "";
        }
        ActivePet pet = source.activePet(player.getUniqueId());
        return pet != null && pet.currentActionId() != null ? pet.currentActionId() : "";
    }

    private String currentActionName(@Nullable OfflinePlayer player) {
        String id = currentActionId(player);
        if (id.isEmpty()) {
            return "";
        }
        Component desc = source.actionDescription(id);
        return desc == null ? id : MessageBundle.plain(player.getPlayer(), desc);
    }

    private String equippedCount(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        return data == null ? "0" : data.equippedCount();
    }

    private String hasPet(@Nullable OfflinePlayer player, String petId) {
        PetDefinition def = source.findDefinition(petId);
        if (def == null) {
            return "false";
        }
        return Boolean.toString(def.permission().isEmpty() || source.hasPermission(player, def.permission()));
    }

    private String isSelected(@Nullable OfflinePlayer player, String petId) {
        PetUserData data = dataOf(player);
        return Boolean.toString(data != null && data.selectedPetId().equalsIgnoreCase(petId));
    }

    private String petEntity(String petId) {
        PetDefinition def = source.findDefinition(petId);
        return def != null ? def.appearance().entityType().name().toLowerCase(Locale.ROOT) : "";
    }

    private String petArchetype(String petId) {
        PetDefinition def = source.findDefinition(petId);
        return def != null ? EntityCapabilityTable.archetype(def.appearance().entityType()).name().toLowerCase(Locale.ROOT) : "";
    }

    private String equippedSlot(@Nullable OfflinePlayer player, String rawSlot) {
        var slot = PetEquipmentController.parseSlot(rawSlot);
        return slot == null ? "" : material(player, PetEquipmentActions.canonicalSlotKey(slot));
    }

    private String material(@Nullable OfflinePlayer player, String key) {
        var data = dataOf(player);
        var equipped = data == null ? null : data.selectedEquipment().get(key);
        return equipped == null ? "" : equipped.material();
    }

    private String hasEquippedSlot(@Nullable OfflinePlayer player, String rawSlot) {
        return Boolean.toString(!equippedSlot(player, rawSlot).isEmpty());
    }

    private String canAction(@Nullable OfflinePlayer player, String actionId) {
        PetDefinition def = selectedDef(player);
        return def != null ? Boolean.toString(source.canAction(actionId, def.appearance().entityType())) : "false";
    }

    private record ManagerSource(PetManagerImpl manager) implements Source {
        @Override public boolean placeholderApiEnabled() { return manager.configHandle().get().core().hooks().placeholderApiEnabled(); }
        @Override public int totalCount() { return manager.definitions().size(); }
        @Override public int activeCount() { return manager.activeCount(); }
        @Override public @Nullable PetUserData userData(UUID id) { return manager.userData(id).orElse(null); }
        @Override public @Nullable PetDefinition findDefinition(String id) {
            CompiledPetTemplate tpl = manager.catalog().find(id);
            return tpl != null ? tpl.definition() : null;
        }
        @Override public int unlockedCount(@Nullable OfflinePlayer p) {
            return p instanceof Player online ? manager.unlockedDefinitions(online).size() : 0;
        }
        @Override public boolean hasPermission(@Nullable OfflinePlayer p, String perm) {
            return p instanceof Player online && manager.permissions().hasPermission(online, perm);
        }
        @Override public @Nullable ActivePet activePet(UUID id) { return manager.livePet(id); }
        @Override public @Nullable Component actionDescription(String id) {
            ActionDslCompiler.CompiledAction act = manager.actionCoordinator().catalog().find(id);
            return act != null ? act.description() : null;
        }
        @Override public boolean canAction(String id, EntityType type) { return manager.actionCoordinator().canExecute(id, type); }
    }
}
