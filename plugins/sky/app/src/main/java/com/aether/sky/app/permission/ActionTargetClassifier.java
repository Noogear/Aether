package com.aether.sky.app.permission;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.item.ItemRegistry;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.policy.ProtectionRuleConfig.ActionSlot;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import org.bukkit.Material;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Vehicle;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Target tables bound to the permission registry of one policy revision. */
public @ThreadSafe
final class ActionTargetClassifier {
    /** Permissions required by one resolved protection route. */
    public record Match(Flag primary, @Nullable Flag secondary, @Nullable Flag rule, int order) {}

    /** Built-in permission slots used by event handlers. */
    public enum Key {
        BUCKET, CONTAINER, DROP, PICKUP, ENTITY_PLACE, ENTITY_BREAK, LEASH, BREED, VEHICLE, FISH, PVP,
        BREAK, PLACE, INTERACT, MANAGE, TRADE, FLUID, PISTONS, FIRE, EXPLOSION, SPAWN, MOB_GRIEF, EXPLOSION_DAMAGE, VISITOR_SAFE, VISITOR_KEEP
    }

    record PrefixRule(String prefix, Match permission) {}

    record CustomMatcher(Map<String, Match> exact, PrefixRule[] prefixes) {
        static final CustomMatcher EMPTY = new CustomMatcher(Map.of(), new PrefixRule[0]);

        boolean isEmpty() { return exact.isEmpty() && prefixes.length == 0; }

        @Nullable Match match(String id) {
            String key = id.toLowerCase(Locale.ROOT);
            Match direct = exact.get(key);
            if (direct != null) return direct;
            for (PrefixRule rule : prefixes) {
                if (key.startsWith(rule.prefix)) return rule.permission;
            }
            return null;
        }
    }

    record MaterialTables(
            Match[] breakTable,
            Match[] placeTable,
            @Nullable Match[] interactBlockTable,
            Match[] physicalTable,
            @Nullable Match[] useItemTable,
            @Nullable Match[] containerBlockTable
    ) {}

    record EntityTables(
            @Nullable Match[] interactTable,
            @Nullable Match[] damageTable,
            @Nullable Match[] containerEntityTable,
            @Nullable Match villagerInteract,
            @Nullable Match vehicleInteract,
            @Nullable Match hangingDamage,
            Match villagerContainer
    ) {}

    record CustomTables(
            CustomMatcher breakCustom,
            CustomMatcher placeCustom,
            CustomMatcher interactBlockCustom,
            CustomMatcher physicalCustom,
            CustomMatcher useItemCustom
    ) {}

    private final Map<ActionSlot, Match> defaults;
    private final Map<ProtectionAction, Match> customDefaults;
    private final Match[] fixed;
    private final Map<ActionSlot, List<Match>> candidates;
    private final boolean blockContainers;
    private final MaterialTables materials;
    private final EntityTables entities;
    private final CustomTables custom;

    ActionTargetClassifier(Map<ActionSlot, Match> defaults, Map<ProtectionAction, Match> customDefaults,
                           Match[] fixed, Map<ActionSlot, List<Match>> candidates, MaterialTables materials, EntityTables entities, CustomTables custom) {
        this.defaults = defaults;
        this.customDefaults = customDefaults;
        this.fixed = fixed;
        this.candidates = candidates;
        this.materials = materials;
        this.entities = entities;
        this.custom = custom;
        blockContainers = java.util.Arrays.stream(materials.containerBlockTable).anyMatch(Objects::nonNull);
    }

    static ActionTargetClassifier compile(ProtectionRuleConfig config, Map<String, Flag> flags) {
        var diag = new ConfigDiagnostics();
        var result = ActionTargetCompiler.compile(config, flags, diag);
        diag.throwIfErrors("sky-protection");
        return result;
    }

    public Match fixed(Key key) { return fixed[key.ordinal()]; }
    public Match defaults(ActionSlot slot) { return Objects.requireNonNull(defaults.get(slot)); }

    int unrestrictedSlots(CompiledPermissions permissions, int index) {
        int allowed = 0;
        for (ActionSlot slot : ActionSlot.values()) {
            Match fallback = defaults.get(slot);
            if (fallback != null && !permissions.allows(index, fallback)) continue;
            boolean all = true;
            for (Match match : candidates.get(slot)) {
                if (!permissions.allows(index, match)) {
                    all = false;
                    break;
                }
            }
            if (all) allowed |= 1 << slot.ordinal();
        }
        if ((allowed & (1 << ActionSlot.USE_ITEM.ordinal())) == 0) {
            allowed &= ~(1 << ActionSlot.INTERACT_ENTITY.ordinal());
            allowed &= ~(1 << ActionSlot.INTERACT_BLOCK.ordinal());
        }
        if (!permissions.allows(index, fixed(Key.BUCKET))) allowed &= ~(1 << ActionSlot.INTERACT_BLOCK.ordinal());
        return allowed;
    }

    public boolean customBreak() { return !custom.breakCustom.isEmpty(); }
    public boolean customPlace() { return !custom.placeCustom.isEmpty(); }
    public boolean customInteract() { return !custom.interactBlockCustom.isEmpty(); }
    public boolean customPhysical() { return !custom.physicalCustom.isEmpty(); }

    public @HotPath
    Match classifyBreak(Material type, @Nullable String id) {
        return matchCustom(custom.breakCustom, id, materials.breakTable[type.ordinal()]);
    }

    public @HotPath
    Match classifyPlace(Material type, @Nullable String id) {
        return matchCustom(custom.placeCustom, id, materials.placeTable[type.ordinal()]);
    }

    public @HotPath
    Match classifyInteractBlock(Material type, @Nullable String id) {
        return matchCustom(custom.interactBlockCustom, id, classifyInteractMaterial(type));
    }

    @HotPath
    Match classifyInteractMaterial(Material type) {
        Match explicit = materials.interactBlockTable[type.ordinal()];
        return explicit != null ? explicit : defaults(ActionSlot.INTERACT_BLOCK);
    }

    public @HotPath
    Match classifyPhysical(Material type, @Nullable String customId) {
        return matchCustom(custom.physicalCustom, customId, materials.physicalTable[type.ordinal()]);
    }

    public @HotPath
    @Nullable Match classifyUseItem(@Nullable ItemStack stack, Material type, @Nullable ItemRegistry items) {
        Match vanilla = materials.useItemTable[type.ordinal()];
        if (custom.useItemCustom.isEmpty() || items == null || stack == null) return vanilla;
        String id = items.identify(stack);
        return id == null ? vanilla : earlier(vanilla, custom.useItemCustom.match(id));
    }

    public @HotPath
    Match classifyInteractEntity(
            Entity target, @Nullable ItemStack handStack, Material handType, @Nullable ItemRegistry items
    ) {
        Match byItem = classifyUseItem(handStack, handType, items);
        if (byItem != null) return byItem;
        Match match = entities.interactTable[target.getType().ordinal()];
        if (target instanceof AbstractVillager) match = earlier(match, entities.villagerInteract);
        if (target instanceof Vehicle) match = earlier(match, entities.vehicleInteract);
        return match != null ? match : defaults(ActionSlot.INTERACT_ENTITY);
    }

    public @HotPath
    Match classifyDamageEntity(Entity target) {
        Match match = entities.damageTable[target.getType().ordinal()];
        if (target instanceof Hanging) match = earlier(match, entities.hangingDamage);
        return match != null ? match : defaults(ActionSlot.DAMAGE_ENTITY);
    }

    public @HotPath
    Match classifyContainer(@Nullable InventoryHolder holder) {
        if (holder instanceof Entity entity) {
            Match byType = entities.containerEntityTable[entity.getType().ordinal()];
            if (holder instanceof AbstractVillager) byType = earlier(byType, entities.villagerContainer);
            if (byType != null) return byType;
        } else if (blockContainers && holder instanceof Container container) {
            Match byMat = materials.containerBlockTable[container.getBlock().getType().ordinal()];
            if (byMat != null) return byMat;
        } else if (blockContainers && holder instanceof DoubleChest) {
            Match byMat = materials.containerBlockTable[Material.CHEST.ordinal()];
            if (byMat != null) return byMat;
        }
        return defaults(ActionSlot.OPEN_CONTAINER);
    }

    public @HotPath
    Match classifyCustomBlockAction(ProtectionAction action, @Nullable String customId) {
        var matcher = switch (action) {
            case CUSTOM_BLOCK_PLACE, FURNITURE_PLACE -> custom.placeCustom;
            case CUSTOM_BLOCK_BREAK, FURNITURE_BREAK -> custom.breakCustom;
            case CUSTOM_BLOCK_INTERACT, FURNITURE_INTERACT -> custom.interactBlockCustom;
            default -> throw new IllegalArgumentException(action.name());
        };
        return matchCustom(matcher, customId, Objects.requireNonNull(customDefaults.get(action)));
    }

    static @Nullable Match earlier(@Nullable Match a, @Nullable Match b) {
        if (a == null) return b;
        return b != null && b.order < a.order ? b : a;
    }

    private static Match matchCustom(CustomMatcher matcher, @Nullable String customId, Match fallback) {
        if (customId == null || matcher.isEmpty()) return fallback;
        Match matched = matcher.match(customId);
        return matched != null && matched.order < fallback.order ? matched : fallback;
    }
}
