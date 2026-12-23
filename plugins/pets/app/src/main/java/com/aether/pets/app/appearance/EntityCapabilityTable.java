package com.aether.pets.app.appearance;

import java.util.HashMap;
import org.bukkit.entity.Display;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.TypedKey;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * O(1) bitmask capability and archetype lookup table for MC 26.3 Bukkit {@link EntityType}s.
 * Drives pose validity, baby scaling, and DataComponent-based equipment slot resolution with zero {@code ItemMeta}.
 */
public final class EntityCapabilityTable {

    /** Broad anatomical grouping shared by pet templates, actions, and UI listings. */
    public enum Archetype {
        HUMANOID, ARMOR_STAND, TAMEABLE, QUADRUPED, FLYING,
        AQUATIC, SLIME_LIKE, STATIC_SHELL, BOSS, DISPLAY
    }

    /** Immutable archetype classification paired with capability bitmask flags. */
    public record Profile(Archetype archetype, int flags) {}

    public static final int FLAG_LIVING = 1;
    public static final int FLAG_ARM_SWING = 1 << 1;
    public static final int FLAG_CROUCH_POSE = 1 << 2;
    public static final int FLAG_SLEEP_POSE = 1 << 3;
    public static final int FLAG_SITTING_POSE = 1 << 4;
    public static final int FLAG_TAMEABLE_SIT = 1 << 5;
    public static final int FLAG_DISPLAY_TRANSFORM = 1 << 6;
    public static final int FLAG_HAND_ITEM = 1 << 7;
    public static final int FLAG_ITEM_DISPLAY_SWAP = 1 << 8;
    public static final int FLAG_FULL_HUMANOID = 1 << 9;
    public static final int FLAG_BODY_WEARER = 1 << 10;
    public static final int FLAG_BABY_AGEABLE = 1 << 11;

    private static final Profile DEFAULT_QUADRUPED = new Profile(Archetype.QUADRUPED, FLAG_LIVING);
    private static final Profile NON_LIVING = new Profile(Archetype.STATIC_SHELL, 0);
    private static final Map<EntityType, Profile> PROFILES = buildProfiles();
    private static final Map<String, EquipmentSlot> EQUIPMENT_SLOTS = Map.ofEntries(
            Map.entry("head", EquipmentSlot.HEAD),
            Map.entry("helmet", EquipmentSlot.HEAD),
            Map.entry("chest", EquipmentSlot.CHEST),
            Map.entry("chestplate", EquipmentSlot.CHEST),
            Map.entry("legs", EquipmentSlot.LEGS),
            Map.entry("leggings", EquipmentSlot.LEGS),
            Map.entry("feet", EquipmentSlot.FEET),
            Map.entry("boots", EquipmentSlot.FEET),
            Map.entry("hand", EquipmentSlot.HAND),
            Map.entry("mainhand", EquipmentSlot.HAND),
            Map.entry("offhand", EquipmentSlot.OFF_HAND),
            Map.entry("body", EquipmentSlot.BODY),
            Map.entry("saddle", EquipmentSlot.SADDLE)
    );

    private EntityCapabilityTable() {}

    private static Map<EntityType, Profile> buildProfiles() {
        EnumMap<EntityType, Profile> map = new EnumMap<>(EntityType.class);
        registerAll(map, Archetype.HUMANOID,
                FLAG_LIVING | FLAG_ARM_SWING | FLAG_CROUCH_POSE | FLAG_SLEEP_POSE | FLAG_HAND_ITEM | FLAG_FULL_HUMANOID,
                EntityType.PLAYER, EntityType.MANNEQUIN);
        registerAll(map, Archetype.HUMANOID,
                FLAG_LIVING | FLAG_ARM_SWING | FLAG_HAND_ITEM | FLAG_FULL_HUMANOID | FLAG_BABY_AGEABLE,
                EntityType.ZOMBIE, EntityType.HUSK, EntityType.DROWNED, EntityType.ZOMBIE_VILLAGER,
                EntityType.ZOMBIFIED_PIGLIN, EntityType.PIGLIN);
        registerAll(map, Archetype.HUMANOID,
                FLAG_LIVING | FLAG_ARM_SWING | FLAG_HAND_ITEM | FLAG_FULL_HUMANOID,
                EntityType.SKELETON, EntityType.STRAY, EntityType.BOGGED, EntityType.PARCHED,
                EntityType.WITHER_SKELETON, EntityType.PIGLIN_BRUTE, EntityType.GIANT);
        registerAll(map, Archetype.HUMANOID,
                FLAG_LIVING | FLAG_ARM_SWING | FLAG_SLEEP_POSE | FLAG_HAND_ITEM | FLAG_BABY_AGEABLE,
                EntityType.VILLAGER);
        registerAll(map, Archetype.HUMANOID,
                FLAG_LIVING | FLAG_ARM_SWING | FLAG_SLEEP_POSE | FLAG_HAND_ITEM,
                EntityType.WANDERING_TRADER);
        registerAll(map, Archetype.HUMANOID,
                FLAG_LIVING | FLAG_ARM_SWING | FLAG_HAND_ITEM,
                EntityType.PILLAGER, EntityType.VINDICATOR, EntityType.EVOKER,
                EntityType.ILLUSIONER, EntityType.WITCH, EntityType.COPPER_GOLEM);
        registerAll(map, Archetype.HUMANOID,
                FLAG_LIVING | FLAG_ARM_SWING,
                EntityType.IRON_GOLEM, EntityType.SNOW_GOLEM, EntityType.ENDERMAN, EntityType.CREAKING);
        map.put(EntityType.CREEPER, new Profile(Archetype.HUMANOID, FLAG_LIVING));
        map.put(EntityType.ARMOR_STAND, new Profile(Archetype.ARMOR_STAND, FLAG_LIVING | FLAG_HAND_ITEM | FLAG_FULL_HUMANOID));
        map.put(EntityType.ITEM_DISPLAY, new Profile(Archetype.DISPLAY, FLAG_DISPLAY_TRANSFORM | FLAG_ITEM_DISPLAY_SWAP));
        registerAll(map, Archetype.DISPLAY, FLAG_DISPLAY_TRANSFORM, EntityType.BLOCK_DISPLAY, EntityType.TEXT_DISPLAY);
        map.put(EntityType.INTERACTION, NON_LIVING);
        registerAnimalsAndCreatures(map);
        return Collections.unmodifiableMap(map);
    }

    private static void registerAnimalsAndCreatures(EnumMap<EntityType, Profile> map) {
        map.put(EntityType.WOLF, new Profile(Archetype.TAMEABLE, FLAG_LIVING | FLAG_TAMEABLE_SIT | FLAG_BODY_WEARER | FLAG_BABY_AGEABLE));
        map.put(EntityType.CAT, new Profile(Archetype.TAMEABLE, FLAG_LIVING | FLAG_TAMEABLE_SIT | FLAG_BABY_AGEABLE));
        map.put(EntityType.PARROT, new Profile(Archetype.FLYING, FLAG_LIVING | FLAG_TAMEABLE_SIT));
        registerAll(map, Archetype.FLYING, FLAG_LIVING | FLAG_ARM_SWING | FLAG_HAND_ITEM, EntityType.ALLAY, EntityType.VEX);
        map.put(EntityType.HAPPY_GHAST, new Profile(Archetype.FLYING, FLAG_LIVING | FLAG_BODY_WEARER | FLAG_BABY_AGEABLE));
        registerAll(map, Archetype.FLYING, FLAG_LIVING | FLAG_BABY_AGEABLE, EntityType.BEE, EntityType.CHICKEN);
        registerAll(map, Archetype.FLYING, FLAG_LIVING,
                EntityType.BAT, EntityType.PHANTOM, EntityType.BLAZE, EntityType.GHAST, EntityType.BREEZE);
        map.put(EntityType.DOLPHIN, new Profile(Archetype.AQUATIC, FLAG_LIVING | FLAG_HAND_ITEM));
        registerAll(map, Archetype.AQUATIC, FLAG_LIVING | FLAG_BODY_WEARER | FLAG_BABY_AGEABLE,
                EntityType.NAUTILUS, EntityType.ZOMBIE_NAUTILUS);
        registerAll(map, Archetype.AQUATIC, FLAG_LIVING | FLAG_BABY_AGEABLE, EntityType.AXOLOTL, EntityType.TURTLE);
        registerAll(map, Archetype.AQUATIC, FLAG_LIVING,
                EntityType.COD, EntityType.SALMON, EntityType.PUFFERFISH, EntityType.TROPICAL_FISH,
                EntityType.SQUID, EntityType.GLOW_SQUID, EntityType.GUARDIAN, EntityType.ELDER_GUARDIAN, EntityType.TADPOLE);
        registerAll(map, Archetype.SLIME_LIKE, FLAG_LIVING, EntityType.SLIME, EntityType.MAGMA_CUBE);
        map.put(EntityType.SHULKER, new Profile(Archetype.STATIC_SHELL, FLAG_LIVING));
        map.put(EntityType.WARDEN, new Profile(Archetype.BOSS, FLAG_LIVING | FLAG_ARM_SWING));
        registerAll(map, Archetype.BOSS, FLAG_LIVING, EntityType.ENDER_DRAGON, EntityType.WITHER);
        registerAll(map, Archetype.QUADRUPED, FLAG_LIVING | FLAG_HAND_ITEM | FLAG_BABY_AGEABLE, EntityType.FOX, EntityType.PANDA);
        registerAll(map, Archetype.QUADRUPED, FLAG_LIVING | FLAG_BODY_WEARER | FLAG_BABY_AGEABLE,
                EntityType.HORSE, EntityType.LLAMA, EntityType.TRADER_LLAMA);
        registerAll(map, Archetype.QUADRUPED, FLAG_LIVING | FLAG_SITTING_POSE | FLAG_BABY_AGEABLE,
                EntityType.CAMEL, EntityType.CAMEL_HUSK);
        registerAll(map, Archetype.QUADRUPED, FLAG_LIVING | FLAG_BABY_AGEABLE,
                EntityType.COW, EntityType.PIG, EntityType.SHEEP, EntityType.DONKEY, EntityType.MULE,
                EntityType.SKELETON_HORSE, EntityType.ZOMBIE_HORSE, EntityType.SNIFFER, EntityType.ARMADILLO,
                EntityType.POLAR_BEAR, EntityType.GOAT, EntityType.HOGLIN, EntityType.STRIDER,
                EntityType.OCELOT, EntityType.RABBIT, EntityType.MOOSHROOM, EntityType.ZOGLIN, EntityType.FROG);
    }

    private static void registerAll(EnumMap<EntityType, Profile> map, Archetype arch, int flags, EntityType... types) {
        Profile profile = new Profile(arch, flags);
        for (EntityType type : types) {
            map.put(type, profile);
        }
    }

    public static boolean isAir(@Nullable Material material) {
        return material == null || material == Material.AIR || material == Material.CAVE_AIR || material == Material.VOID_AIR;
    }

    /** Resolves a canonical Bukkit {@link EquipmentSlot} from config or command alias tokens. */
    public static @Nullable EquipmentSlot parseEquipmentSlot(@Nullable String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return null;
        }
        String norm = rawKey.trim().toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        return EQUIPMENT_SLOTS.get(norm);
    }

    public static Profile profile(@Nullable EntityType type) {
        return type == null ? DEFAULT_QUADRUPED : PROFILES.getOrDefault(type, DEFAULT_QUADRUPED);
    }

    public static int flags(@Nullable EntityType type) { return profile(type).flags(); }
    public static Archetype archetype(@Nullable EntityType type) { return profile(type).archetype(); }
    public static boolean isLiving(@Nullable EntityType type) { return (flags(type) & FLAG_LIVING) != 0; }
    public static boolean supportsArmSwing(@Nullable EntityType type) { return (flags(type) & FLAG_ARM_SWING) != 0; }
    public static boolean supportsCrouchPose(@Nullable EntityType type) { return (flags(type) & FLAG_CROUCH_POSE) != 0; }
    public static boolean supportsSleepPose(@Nullable EntityType type) { return (flags(type) & FLAG_SLEEP_POSE) != 0; }
    public static boolean supportsSittingPose(@Nullable EntityType type) { return (flags(type) & FLAG_SITTING_POSE) != 0; }
    public static boolean supportsTameableSit(@Nullable EntityType type) { return (flags(type) & FLAG_TAMEABLE_SIT) != 0; }
    public static boolean supportsDisplayTransform(@Nullable EntityType type) { return (flags(type) & FLAG_DISPLAY_TRANSFORM) != 0; }
    public static boolean supportsHandItem(@Nullable EntityType type) { return (flags(type) & FLAG_HAND_ITEM) != 0; }
    public static boolean supportsItemDisplaySwap(@Nullable EntityType type) { return (flags(type) & FLAG_ITEM_DISPLAY_SWAP) != 0; }
    public static boolean supportsBaby(@Nullable EntityType type) { return (flags(type) & FLAG_BABY_AGEABLE) != 0; }

    public static boolean supportsAnyEquipment(@Nullable EntityType type) {
        return (flags(type) & (FLAG_FULL_HUMANOID | FLAG_HAND_ITEM | FLAG_BODY_WEARER | FLAG_ITEM_DISPLAY_SWAP)) != 0;
    }

    /** Returns whether {@code pose} is visually meaningful for {@code type} on MC 26.3+. */
    public static boolean isPoseSupported(@Nullable EntityType type, @Nullable Pose pose) {
        if (type == null || pose == null || type == EntityType.ARMOR_STAND) {
            return false;
        }
        int f = flags(type);
        if ((f & FLAG_LIVING) == 0) {
            return false;
        }
        return switch (pose) {
            case STANDING, SWIMMING, DYING -> true;
            case SNEAKING, FALL_FLYING, SPIN_ATTACK -> (f & FLAG_CROUCH_POSE) != 0;
            case SLEEPING -> (f & FLAG_SLEEP_POSE) != 0;
            case SITTING -> (f & FLAG_SITTING_POSE) != 0;
            case ROARING, EMERGING -> type == EntityType.WARDEN;
            case SNIFFING, DIGGING -> type == EntityType.SNIFFER || type == EntityType.WARDEN;
            case CROAKING, USING_TONGUE -> type == EntityType.FROG;
            case LONG_JUMPING -> type == EntityType.GOAT || type == EntityType.FROG;
            case INHALING, SHOOTING -> type == EntityType.BREEZE;
            default -> false;
        };
    }

    /** Resolves the target Bukkit {@link EquipmentSlot} for equipping {@code item} onto {@code entityType}. */
    public static Optional<EquipmentSlot> resolveTargetSlot(
            @Nullable EntityType entityType, @Nullable ItemStack item, boolean allowCustomHats
    ) {
        if (entityType == null || item == null || isAir(item.getType())) {
            return Optional.empty();
        }
        int f = flags(entityType);
        if ((f & FLAG_ITEM_DISPLAY_SWAP) != 0) {
            return Optional.of(EquipmentSlot.HAND);
        }
        var equippable = item.getData(DataComponentTypes.EQUIPPABLE);
        if (!isEntityAllowed(entityType, f, equippable)) {
            return Optional.empty();
        }
        boolean customHat = isCustomHat(item, f, equippable != null, allowCustomHats);
        return resolveSlotByFlags(f, equippable != null ? equippable.slot() : null, customHat);
    }

    private static boolean isEntityAllowed(
            EntityType entityType, int f, io.papermc.paper.datacomponent.item.@Nullable Equippable equippable
    ) {
        if (equippable == null || (f & FLAG_BODY_WEARER) == 0 || equippable.allowedEntities() == null) {
            return true;
        }
        return equippable.allowedEntities().contains(TypedKey.create(RegistryKey.ENTITY_TYPE, entityType.key()));
    }

    private static boolean isCustomHat(ItemStack item, int f, boolean hasEquippable, boolean allowCustomHats) {
        return allowCustomHats && !hasEquippable && (f & FLAG_FULL_HUMANOID) != 0
                && (item.hasData(DataComponentTypes.CUSTOM_MODEL_DATA)
                || item.isDataOverridden(DataComponentTypes.ITEM_MODEL));
    }

    private static Optional<EquipmentSlot> resolveSlotByFlags(int f, @Nullable EquipmentSlot declared, boolean customHat) {
        if ((f & FLAG_FULL_HUMANOID) != 0) {
            if (declared == null) {
                return Optional.of(customHat ? EquipmentSlot.HEAD : EquipmentSlot.HAND);
            }
            return Optional.of(switch (declared) {
                case HEAD, CHEST, LEGS, FEET, OFF_HAND -> declared;
                default -> EquipmentSlot.HAND;
            });
        }
        if ((f & FLAG_BODY_WEARER) != 0
                && (declared == EquipmentSlot.BODY || declared == EquipmentSlot.SADDLE)) {
            return Optional.of(declared);
        }
        return (f & FLAG_HAND_ITEM) != 0 ? Optional.of(EquipmentSlot.HAND) : Optional.empty();
    }

    private static final Display.Billboard[] BILLBOARDS = Display.Billboard.values();

    static Display.Billboard parseBillboard(@Nullable Object raw) {
        if (raw instanceof Number n) {
            int idx = n.intValue();
            if (idx >= 0 && idx < BILLBOARDS.length) {
                return BILLBOARDS[idx];
            }
        }
        if (raw instanceof String s) {
            try {
                return Display.Billboard.valueOf(s.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                throw new IllegalArgumentException("Unknown billboard " + s);
            }
        }
        return Display.Billboard.FIXED;
    }

    static Map<String, EntityType> buildEntityIndex() {
        Map<String, EntityType> map = new HashMap<>(EntityType.values().length * 2);
        for (EntityType type : EntityType.values()) {
            map.put(type.name().toLowerCase(Locale.ROOT), type);
        }
        return Map.copyOf(map);
    }
}
