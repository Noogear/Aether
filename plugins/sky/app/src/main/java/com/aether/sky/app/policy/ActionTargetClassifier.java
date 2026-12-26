package com.aether.sky.app.policy;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.ItemRegistry;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.app.policy.ProtectionRuleConfig.CustomDefaults;
import com.aether.sky.app.policy.ProtectionRuleConfig.Defaults;
import com.aether.sky.app.policy.ProtectionRuleConfig.FlagPair;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Vehicle;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Compile-time flattened protection target classifier mapping vanilla materials, tags, entities,
 * and AetherLib custom blocks/items into permission {@link FlagPair}s in O(1) on hot paths.
 */
@ThreadSafe
public final class ActionTargetClassifier {

    record PrefixRule(String prefix, FlagPair permission) {}

    record CustomMatcher(Map<String, FlagPair> exact, PrefixRule[] prefixes) {
        static final CustomMatcher EMPTY = new CustomMatcher(Map.of(), new PrefixRule[0]);

        boolean isEmpty() { return exact.isEmpty() && prefixes.length == 0; }

        @Nullable FlagPair match(String id) {
            String key = id.toLowerCase(Locale.ROOT);
            FlagPair direct = exact.get(key);
            if (direct != null) return direct;
            for (PrefixRule rule : prefixes) {
                if (key.startsWith(rule.prefix)) return rule.permission;
            }
            return null;
        }
    }

    record MaterialTables(
            FlagPair[] breakTable,
            FlagPair[] placeTable,
            @Nullable FlagPair[] interactBlockTable,
            FlagPair[] physicalTable,
            @Nullable String[] physicalRuleTable,
            @Nullable FlagPair[] useItemTable,
            @Nullable FlagPair[] containerBlockTable
    ) {}

    record EntityTables(
            @Nullable FlagPair[] interactTable,
            @Nullable FlagPair[] damageTable,
            @Nullable FlagPair[] containerEntityTable,
            @Nullable FlagPair villagerInteract,
            @Nullable FlagPair vehicleInteract,
            @Nullable FlagPair hangingDamage,
            FlagPair villagerContainer
    ) {}

    record CustomTables(
            CustomMatcher breakCustom,
            CustomMatcher placeCustom,
            CustomMatcher interactBlockCustom,
            CustomMatcher physicalCustom,
            CustomMatcher useItemCustom
    ) {}

    private final Defaults defaults;
    private final MaterialTables materials;
    private final EntityTables entities;
    private final CustomTables custom;

    ActionTargetClassifier(Defaults defaults, MaterialTables materials, EntityTables entities, CustomTables custom) {
        this.defaults = defaults;
        this.materials = materials;
        this.entities = entities;
        this.custom = custom;
    }

    /** Compiles {@code config} into O(1) ordinal arrays and custom-ID matchers, reporting target diagnostics. */
    public static ActionTargetClassifier compile(ProtectionRuleConfig config, @Nullable ConfigDiagnostics diag) {
        return ActionTargetCompiler.compile(config, diag);
    }

    /** Compiles {@code config} into O(1) ordinal arrays and custom-ID matchers without a diagnostics sink. */
    public static ActionTargetClassifier compile(ProtectionRuleConfig config) {
        return ActionTargetCompiler.compile(config, null);
    }

    /** Validates that every configured primary, secondary, and rule permission exists in {@code knownFlag}. */
    public static void validatePermissions(ProtectionRuleConfig config, Predicate<String> knownFlag) {
        ActionTargetCompiler.validatePermissions(config, knownFlag);
    }

    public Defaults defaults() { return defaults; }

    @HotPath
    public FlagPair classifyBreak(Block block, @Nullable BlockRegistry blocks) {
        if (!custom.breakCustom.isEmpty() && blocks != null) {
            String customId = blocks.identify(block);
            if (customId != null) {
                FlagPair matched = custom.breakCustom.match(customId);
                if (matched != null) return matched;
            }
        }
        return materials.breakTable[block.getType().ordinal()];
    }

    @HotPath
    public FlagPair classifyBreakMaterial(Material type) {
        return materials.breakTable[type.ordinal()];
    }

    @HotPath
    public FlagPair classifyPlace(Material type, @Nullable String customBlockId) {
        if (customBlockId != null && !custom.placeCustom.isEmpty()) {
            FlagPair matched = custom.placeCustom.match(customBlockId);
            if (matched != null) return matched;
        }
        return materials.placeTable[type.ordinal()];
    }

    @HotPath
    public FlagPair classifyInteractBlock(Block block, @Nullable BlockRegistry blocks) {
        if (!custom.interactBlockCustom.isEmpty() && blocks != null) {
            String customId = blocks.identify(block);
            if (customId != null) {
                FlagPair matched = custom.interactBlockCustom.match(customId);
                if (matched != null) return matched;
            }
        }
        return classifyInteractMaterial(block.getType());
    }

    @HotPath
    public FlagPair classifyInteractMaterial(Material type) {
        FlagPair explicit = materials.interactBlockTable[type.ordinal()];
        return explicit != null ? explicit : defaults.vanilla().interactBlock();
    }

    @HotPath
    public FlagPair classifyPhysical(Block block, @Nullable BlockRegistry blocks) {
        if (!custom.physicalCustom.isEmpty() && blocks != null) {
            String customId = blocks.identify(block);
            if (customId != null) {
                FlagPair matched = custom.physicalCustom.match(customId);
                if (matched != null) return matched;
            }
        }
        return materials.physicalTable[block.getType().ordinal()];
    }

    @HotPath
    public FlagPair classifyPhysicalMaterial(Material type) {
        return materials.physicalTable[type.ordinal()];
    }

    @HotPath
    public @Nullable String physicalRule(Material type) {
        return materials.physicalRuleTable[type.ordinal()];
    }

    @HotPath
    public @Nullable FlagPair classifyUseItem(@Nullable ItemStack stack, Material type, @Nullable ItemRegistry items) {
        if (!custom.useItemCustom.isEmpty() && items != null && stack != null) {
            String customId = items.identify(stack);
            if (customId != null) {
                FlagPair matched = custom.useItemCustom.match(customId);
                if (matched != null) return matched;
            }
        }
        return materials.useItemTable[type.ordinal()];
    }

    @HotPath
    public FlagPair classifyInteractEntity(
            Entity target, @Nullable ItemStack handStack, Material handType, @Nullable ItemRegistry items
    ) {
        FlagPair byItem = classifyUseItem(handStack, handType, items);
        if (byItem != null) return byItem;
        FlagPair byType = entities.interactTable[target.getType().ordinal()];
        if (byType != null) return byType;
        if (target instanceof AbstractVillager && entities.villagerInteract != null) return entities.villagerInteract;
        if (target instanceof Vehicle && entities.vehicleInteract != null) return entities.vehicleInteract;
        return defaults.vanilla().interactEntity();
    }

    @HotPath
    public FlagPair classifyDamageEntity(Entity target) {
        FlagPair byType = entities.damageTable[target.getType().ordinal()];
        if (byType != null) return byType;
        if (target instanceof Hanging && entities.hangingDamage != null) return entities.hangingDamage;
        return defaults.vanilla().damageEntity();
    }

    @HotPath
    public FlagPair classifyContainer(@Nullable InventoryHolder holder) {
        if (holder instanceof AbstractVillager) return entities.villagerContainer;
        if (holder instanceof Entity entity) {
            FlagPair byType = entities.containerEntityTable[entity.getType().ordinal()];
            if (byType != null) return byType;
        } else if (holder instanceof Container container) {
            FlagPair byMat = materials.containerBlockTable[container.getBlock().getType().ordinal()];
            if (byMat != null) return byMat;
        } else if (holder instanceof DoubleChest) {
            FlagPair byMat = materials.containerBlockTable[Material.CHEST.ordinal()];
            if (byMat != null) return byMat;
        }
        return defaults.vanilla().openContainer();
    }

    @HotPath
    public FlagPair classifyCustomBlockAction(ProtectionAction action, @Nullable String customId) {
        CustomDefaults cd = defaults.custom();
        return switch (action) {
            case CUSTOM_BLOCK_PLACE -> matchCustom(custom.placeCustom, customId, cd.customBlockPlace());
            case CUSTOM_BLOCK_BREAK -> matchCustom(custom.breakCustom, customId, cd.customBlockBreak());
            case CUSTOM_BLOCK_INTERACT -> matchCustom(custom.interactBlockCustom, customId, cd.customBlockInteract());
            case FURNITURE_PLACE -> matchCustom(custom.placeCustom, customId, cd.furniturePlace());
            case FURNITURE_BREAK -> matchCustom(custom.breakCustom, customId, cd.furnitureBreak());
            case FURNITURE_INTERACT -> matchCustom(custom.interactBlockCustom, customId, cd.furnitureInteract());
            default -> defaults.vanilla().interactBlock();
        };
    }

    public boolean hasCustomBlockRules() {
        return !custom.breakCustom.isEmpty() || !custom.placeCustom.isEmpty()
                || !custom.interactBlockCustom.isEmpty() || !custom.physicalCustom.isEmpty();
    }

    private static FlagPair matchCustom(CustomMatcher matcher, @Nullable String customId, FlagPair fallback) {
        if (customId == null || matcher.isEmpty()) return fallback;
        FlagPair matched = matcher.match(customId);
        return matched != null ? matched : fallback;
    }
}
