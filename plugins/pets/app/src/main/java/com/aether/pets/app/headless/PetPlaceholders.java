package com.aether.pets.app.headless;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.action.ActionDslCompiler;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.pet.PetEquipmentController;
import com.aether.pets.app.pet.PetManagerImpl;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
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
        @Nullable String actionDescription(String actionId);
        @Nullable Material decodeEquipmentMaterial(@Nullable String encoded);
        boolean canAction(String actionId, EntityType entityType);
    }

    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private final Source source;
    private final PlaceholderService service;
    private final MessageCatalog messages;

    public PetPlaceholders(PetManagerImpl manager, PlaceholderService service, MessageCatalog messages) {
        this(new ManagerSource(manager), service, messages);
    }

    public PetPlaceholders(Source source, PlaceholderService service, MessageCatalog messages) {
        this.source = source;
        this.service = service;
        this.messages = messages;
    }

    /** Registers the {@code aetherpets} namespace when hooks are enabled and binds it to {@code scope}. */
    public ResourceScope.@Nullable Registration register(ResourceScope scope) {
        if (!source.placeholderApiEnabled()) {
            return null;
        }
        return scope.own(service.registerNamespace(buildNamespace()));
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
                .exact("pet_name", p -> petDisplayPlain(selectedDef(p)))
                .exact("pet_display", p -> petDisplayRaw(selectedDef(p)))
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
                .exact("enabled_status", p -> plainLang(isFlag(p, PetUserData::enabled) ? "status.enabled" : "status.disabled"))
                .exact("active", p -> Boolean.toString(p != null && source.activePet(p.getUniqueId()) != null))
                .exact("nametag_visible", p -> Boolean.toString(isFlag(p, PetUserData::nicknameVisible)))
                .exact("nametag_status", p -> plainLang(isFlag(p, PetUserData::nicknameVisible) ? "status.shown" : "status.hidden"))
                .exact("random", p -> Boolean.toString(isFlag(p, PetUserData::randomOnRespawn)))
                .exact("random_status", p -> plainLang(isFlag(p, PetUserData::randomOnRespawn) ? "status.enabled" : "status.disabled"))
                .exact("mode", this::modeId)
                .exact("mode_display", this::modeDisplay)
                .exact("hide_others", p -> Boolean.toString(isFlag(p, PetUserData::hideOthers)));
    }

    private void registerPrefixRoutes(CompiledNamespace.Builder b) {
        b.prefix("has_pet_", this::hasPet)
                .prefix("is_selected_", this::isSelected)
                .prefix("pet_name_", (p, id) -> petDisplayPlain(source.findDefinition(id)))
                .prefix("pet_display_", (p, id) -> petDisplayRaw(source.findDefinition(id)))
                .prefix("pet_entity_", (p, id) -> petEntity(id))
                .prefix("pet_archetype_", (p, id) -> petArchetype(id))
                .prefix("equipped_", this::equippedSlot)
                .prefix("has_equipped_", this::hasEquippedSlot)
                .prefix("can_action_", this::canAction);
    }

    private String plainLang(String key) {
        return PLAIN.serialize(messages.render(key));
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
        PetUserData data = dataOf(player);
        return data != null ? data.mode().id() : "";
    }

    private String modeDisplay(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        return data != null ? plainLang("mode." + data.mode().id()) : "";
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

    private static String petDisplayRaw(@Nullable PetDefinition def) {
        return def != null ? def.displayName() : "";
    }

    private static String petDisplayPlain(@Nullable PetDefinition def) {
        return def != null ? SafeMiniMessage.plainText(SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, def.displayName())) : "";
    }

    private boolean hasNickname(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        return data != null && data.nickname() != null && !data.nickname().isBlank();
    }

    private String effectiveNickname(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        if (data != null && data.nickname() != null && !data.nickname().isBlank()) {
            return data.nickname();
        }
        return petDisplayPlain(selectedDef(player));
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
        String desc = source.actionDescription(id);
        return desc != null && !desc.isEmpty() ? desc : id;
    }

    private String equippedCount(@Nullable OfflinePlayer player) {
        PetUserData data = dataOf(player);
        return data == null ? "0" : Integer.toString(data.equipmentForPet(data.selectedPetId()).size());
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
        PetUserData data = dataOf(player);
        var slot = data != null ? PetEquipmentController.parseSlot(rawSlot) : null;
        if (data == null || slot == null) {
            return "";
        }
        Material mat = source.decodeEquipmentMaterial(data.equipmentForPet(data.selectedPetId(), PetEquipmentActions.canonicalSlotKey(slot)));
        return mat != null ? mat.name().toLowerCase(Locale.ROOT) : "";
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
        @Override public int activeCount() { return manager.activePets().size(); }
        @Override public @Nullable PetUserData userData(UUID id) { return manager.userData(id).orElse(null); }
        @Override public @Nullable PetDefinition findDefinition(String id) {
            CompiledPetTemplate tpl = manager.catalog().find(id);
            return tpl != null ? tpl.definition() : null;
        }
        @Override public int unlockedCount(@Nullable OfflinePlayer p) {
            return p instanceof Player online ? manager.unlockedDefinitions(online).size() : 0;
        }
        @Override public boolean hasPermission(@Nullable OfflinePlayer p, String perm) {
            return p instanceof Player online && online.hasPermission(perm);
        }
        @Override public @Nullable ActivePet activePet(UUID id) { return manager.activePet(id).orElse(null); }
        @Override public @Nullable String actionDescription(String id) {
            ActionDslCompiler.CompiledAction act = manager.actionCoordinator().catalog().find(id);
            return act != null ? act.description() : null;
        }
        @Override public @Nullable Material decodeEquipmentMaterial(@Nullable String enc) {
            var item = manager.equipmentController().decodeItem(enc);
            return item != null ? item.getType() : null;
        }
        @Override public boolean canAction(String id, EntityType type) { return manager.actionCoordinator().canExecute(id, type); }
    }
}
