package com.aether.pets.app.pet;

import com.aether.engine.item.ItemMatcher;
import com.aether.engine.item.ItemRegistry;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.config.PetsCoreConfig;
import com.aether.pets.app.config.PetsVisualConfig;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.papermc.paper.datacomponent.DataComponentTypes;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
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

    private record FilterCacheEntry(
            PetsVisualConfig.EquipFilterConfig config,
            @Nullable ItemRegistry registry,
            CompiledEquipFilter compiled
    ) {}

    private static final int MAX_DECODE_CACHE = 1_024;

    private final Cache<String, ItemStack> decodeCache = Caffeine.newBuilder()
            .maximumSize(MAX_DECODE_CACHE)
            .build();
    private volatile @Nullable FilterCacheEntry filterCache;

    /** Serializes a Bukkit {@link ItemStack} via native Paper 26.3 byte encoding into Base64. */
    public String encodeItem(ItemStack item) {
        return Base64.getEncoder().encodeToString(item.serializeAsBytes());
    }

    /** Decodes a Base64-encoded {@link ItemStack}, reusing cached immutable prototypes when available. */
    public @Nullable ItemStack decodeItem(@Nullable String base64) {
        if (base64 == null || base64.isBlank()) {
            return null;
        }
        ItemStack cached = decodeCache.getIfPresent(base64);
        if (cached != null) {
            return cached.clone();
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(base64);
            ItemStack item = ItemStack.deserializeBytes(bytes);
            if (EntityCapabilityTable.isAir(item.getType())) {
                return null;
            }
            decodeCache.put(base64, item.clone());
            return item;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** Resolves a canonical Bukkit {@link EquipmentSlot} from persisted or command slot keys. */
    public static @Nullable EquipmentSlot parseSlot(@Nullable String rawKey) {
        return EntityCapabilityTable.parseEquipmentSlot(rawKey);
    }

    /** Compiles equipment allow/deny tokens and unequip triggers into composable {@link ItemMatcher}s. */
    public static CompiledEquipFilter compileFilter(
            PetsVisualConfig.EquipFilterConfig filter, @Nullable ItemRegistry items
    ) {
        List<ItemMatcher> matchers = new ArrayList<>(filter.materials().size());
        for (int i = 0, n = filter.materials().size(); i < n; i++) {
            ItemMatcher matcher = compileToken(filter.materials().get(i), items);
            if (matcher != null) {
                matchers.add(matcher);
            }
        }
        ItemMatcher materialMatcher = switch (matchers.size()) {
            case 0 -> null;
            case 1 -> matchers.getFirst();
            default -> ItemMatcher.anyOf(matchers.toArray(ItemMatcher[]::new));
        };
        ItemMatcher unequipMatcher = compileToken(filter.unequipMaterial(), items);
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
            if (!EntityCapabilityTable.isAir(built.getType())) {
                merged.put(entry.getKey(), built);
            }
        }
        ItemStack displayOverride = null;
        if (userData != null) {
            Map<String, String> scoped = userData.equipmentForPet(template.definition().id());
            boolean displaySwap = EntityCapabilityTable.supportsItemDisplaySwap(
                    template.definition().appearance().entityType()
            );
            for (var entry : scoped.entrySet()) {
                ItemStack item = decodeItem(entry.getValue());
                if (item == null) {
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
        }
        return new ResolvedEquipment(merged.isEmpty() ? Map.of() : Map.copyOf(merged), displayOverride);
    }

    /** Returns {@code true} if {@code item} matches the configured unequip trigger material or custom ID. */
    public boolean isUnequipItem(ItemStack item, PetsVisualConfig.EquipFilterConfig filter) {
        return isUnequipItem(item, filter, null);
    }

    /** Returns {@code true} if {@code item} matches the configured unequip trigger material or custom ID. */
    public boolean isUnequipItem(
            ItemStack item, PetsVisualConfig.EquipFilterConfig filter, @Nullable ItemRegistry items
    ) {
        ItemMatcher matcher = resolveFilter(filter, items).unequipMatcher();
        return matcher != null && matcher.matches(item);
    }

    /** Evaluates blacklist/whitelist and DataComponent safety rules against {@code item}. */
    public boolean isAllowed(
            ItemStack item, PetsVisualConfig.EquipFilterConfig filter, @Nullable ItemRegistry items
    ) {
        if (EntityCapabilityTable.isAir(item.getType())) {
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
        ItemMatcher materialMatcher = resolveFilter(filter, items).materialMatcher();
        if (materialMatcher == null) {
            return filter.mode() == PetsCoreConfig.FilterMode.BLACK_LIST;
        }
        boolean matched = materialMatcher.matches(item);
        return filter.mode() == PetsCoreConfig.FilterMode.WHITE_LIST ? matched : !matched;
    }

    private CompiledEquipFilter resolveFilter(
            PetsVisualConfig.EquipFilterConfig filter, @Nullable ItemRegistry items
    ) {
        FilterCacheEntry cached = this.filterCache;
        if (cached != null && cached.config() == filter && cached.registry() == items) {
            return cached.compiled();
        }
        CompiledEquipFilter compiled = compileFilter(filter, items);
        this.filterCache = new FilterCacheEntry(filter, items, compiled);
        return compiled;
    }

    private static @Nullable ItemMatcher compileToken(@Nullable String rawToken, @Nullable ItemRegistry items) {
        if (rawToken == null) {
            return null;
        }
        String token = rawToken.trim();
        if (token.isEmpty()) {
            return null;
        }
        if (token.indexOf(':') >= 0) {
            return items != null ? ItemMatcher.customItem(token, items) : ItemMatcher.customItem(token);
        }
        Material mat = Material.matchMaterial(token);
        if (mat != null) {
            return ItemMatcher.material(mat);
        }
        return items != null ? ItemMatcher.customItem(token, items) : ItemMatcher.customItem(token);
    }

    private static boolean isCustomComponentItem(ItemStack item, @Nullable ItemRegistry items) {
        if (item.hasData(DataComponentTypes.CUSTOM_MODEL_DATA)
                || item.isDataOverridden(DataComponentTypes.ITEM_MODEL)
                || !item.getPersistentDataContainer().isEmpty()) {
            return true;
        }
        return items != null && items.identify(item) != null;
    }
}
