package com.aether.pets.app.pet;

import net.kyori.adventure.sound.Sound;
import com.aether.pets.app.appearance.PetTemplateLoader;
import org.bukkit.Bukkit;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.Materials;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.config.PetsCoreConfig;
import com.aether.pets.app.config.PetsVisualConfig;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.papermc.paper.datacomponent.DataComponentTypes;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Base64;
import java.util.EnumMap;
import java.util.Map;

/**
 * Decodes, caches, merges, and filters pet equipment using Paper 26.3 native byte serialization
 * and {@link DataComponentTypes} with zero {@code ItemMeta} access.
 */
public final class PetEquipmentController {

    /** Merged equipment snapshot ready to render on a virtual pet scene node. */
    public record ResolvedEquipment(
            Map<EquipmentSlot, ItemStack> slots,
            @Nullable ItemStack displayItemOverride
    ) {}

    /** Pre-compiled {@link ItemMatcher} predicates for equipment filter and unequip trigger checks. */
    public record CompiledEquipFilter(
            @Nullable ItemMatcher materialMatcher,
            @Nullable ItemMatcher unequipMatcher
    ) {}

    private static final Logger LOG = LoggerFactory.getLogger(PetEquipmentController.class);
    private static final int MAX_DECODE_CACHE = 1_024;

    private final Cache<String, ItemStack> decodeCache = Caffeine.newBuilder()
            .maximumSize(MAX_DECODE_CACHE)
            .build();
    private volatile @Nullable CompiledEquipFilter compiled;

    /** Serializes a Bukkit {@link ItemStack} via native Paper 26.3 byte encoding into Base64. */
    public String encodeItem(ItemStack item) {
        return Base64.getEncoder().encodeToString(item.serializeAsBytes());
    }

    /** Decodes a Base64-encoded {@link ItemStack}, reusing cached immutable prototypes when available. */
    public ItemStack decodeItem(String base64) {
        if (base64.isBlank()) {
            throw new IllegalArgumentException("Encoded item payload is blank");
        }
        ItemStack cached = decodeCache.get(base64, key -> {
            ItemStack item = ItemStack.deserializeBytes(Base64.getDecoder().decode(key));
            if (Materials.isAir(item.getType())) {
                throw new IllegalStateException("Decoded equipment item is air");
            }
            return item;
        });
        return cached.clone();
    }

    public static @Nullable EquipmentSlot parseSlot(@Nullable String rawKey) {
        return EntityCapabilityTable.parseEquipmentSlot(rawKey);
    }

    /** Compiles equipment allow/deny tokens and unequip triggers into composable {@link ItemMatcher}s. */
    public static CompiledEquipFilter compileFilter(
            PetsVisualConfig.EquipFilterConfig filter, @Nullable ItemRegistry items
    ) {
        var materialMatcher = ItemMatcher.fromTokens(filter.materials(), items);
        var token = filter.unequipMaterial();
        var unequipMatcher = token.isBlank() ? null : ItemMatcher.fromToken(token, items);
        return new CompiledEquipFilter(materialMatcher, unequipMatcher);
    }

    /** Merges template default equipment with persisted player-scoped overrides. */
    public ResolvedEquipment resolve(
            CompiledPetTemplate template,
            @Nullable PetUserData userData,
            @Nullable Player owner,
            @Nullable ItemRegistry items
    ) {
        Map<EquipmentSlot, ItemStack> merged = new EnumMap<>(EquipmentSlot.class);
        for (var entry : template.templateEquipment().entrySet()) {
            ItemStack built = entry.getValue().build(items, null, owner, null);
            if (!Materials.isAir(built.getType())) {
                merged.put(entry.getKey(), built);
            }
        }
        ItemStack displayOverride = template.kind() == PetTemplateLoader.AppearanceKind.ITEM_DISPLAY
                && template.menuItem() != null && template.menuItem().customItemId() != null
                ? template.menuItem().build(items, null, owner, null) : null;
        if (userData == null) return new ResolvedEquipment(Map.copyOf(merged), displayOverride);
        Map<String, String> scoped = userData.equipmentForPet(template.definition().id());
        boolean displaySwap = EntityCapabilityTable.supportsItemDisplaySwap(
                template.definition().appearance().entityType()
        );
        for (var entry : scoped.entrySet()) {
            ItemStack item;
            try {
                item = decodeItem(entry.getValue());
            } catch (RuntimeException invalid) {
                LOG.error("Skipping corrupt pet equipment slot={} pet={} owner={}",
                        entry.getKey(), template.definition().id(), userData.uuid(), invalid);
                continue;
            }
            if (displaySwap) {
                displayOverride = item;
                continue;
            }
            EquipmentSlot slot = parseSlot(entry.getKey());
            if (slot != null) {
                merged.put(slot, item);
            }
        }
        return new ResolvedEquipment(merged.isEmpty() ? Map.of() : Map.copyOf(merged), displayOverride);
    }

    /** Returns {@code true} if {@code item} matches the configured unequip trigger material or custom ID. */
    public boolean isUnequipItem(ItemStack item) {
        ItemMatcher matcher = compiled == null ? null : compiled.unequipMatcher();
        return matcher != null && matcher.matches(item);
    }

    /** Evaluates blacklist/whitelist and DataComponent safety rules against {@code item}. */
    public boolean isAllowed(
            ItemStack item, PetsVisualConfig.EquipFilterConfig filter, @Nullable ItemRegistry items
    ) {
        if (compiled == null || Materials.isAir(item.getType())) {
            return false;
        }
        if (filter.blockNamedItems() && item.isDataOverridden(DataComponentTypes.CUSTOM_NAME)) {
            return false;
        }
        if (filter.blockEnchantedItems()) {
            var ench = item.getData(DataComponentTypes.ENCHANTMENTS);
            if (ench != null && !ench.enchantments().isEmpty()) {
                return false;
            }
        }
        if (filter.blockCustomItems() && isCustomComponentItem(item, items)) {
            return false;
        }
        ItemMatcher materialMatcher = compiled.materialMatcher();
        if (materialMatcher == null) {
            return filter.mode() == PetsCoreConfig.FilterMode.BLACK_LIST;
        }
        boolean matched = materialMatcher.matches(item);
        return filter.mode() == PetsCoreConfig.FilterMode.WHITE_LIST ? matched : !matched;
    }

    private static boolean isCustomComponentItem(ItemStack item, @Nullable ItemRegistry items) {
        if (item.hasData(DataComponentTypes.CUSTOM_MODEL_DATA)
                || item.isDataOverridden(DataComponentTypes.ITEM_MODEL)
                || !item.getPersistentDataContainer().isEmpty()) {
            return true;
        }
        return items != null && items.identify(item) != null;
    }

    private volatile @Nullable Sound equipSound;
    private volatile @Nullable Sound unequipSound;

    public void prepare(PetsVisualConfig.InteractionConfig interaction, ItemRegistry items, float scale) {
        compiled = interaction.equip().enabled() ? compileFilter(interaction.filter(), items) : null;
        if (scale <= 0) {
            equipSound = null;
            unequipSound = null;
            return;
        }
        equipSound = feedback(interaction.equipSound(), scale);
        unequipSound = feedback(interaction.unequipSound(), scale);
    }

    private static @Nullable Sound feedback(String raw, float volume) {
        if (raw.isBlank()) return null;
        Sound sound = com.aether.pets.app.config.PetsVisualConfig.parseCompactSound(raw);
        return Sound.sound(sound.name(), sound.source(), sound.volume() * volume, sound.pitch());
    }

    public void feedback(Player player, boolean removed) {
        Sound sound = removed ? unequipSound : equipSound;
        if (sound != null) player.playSound(sound);
    }
}
