package com.aether.pets.app.appearance;

import com.aether.engine.scene.EntityStatePatch;
import org.bukkit.DyeColor;
import org.bukkit.entity.Rabbit;
import org.bukkit.entity.Horse;
import org.bukkit.entity.Llama;
import org.bukkit.entity.Allay;
import org.bukkit.entity.Armadillo;
import org.bukkit.entity.Axolotl;
import org.bukkit.entity.Bat;
import org.bukkit.entity.Bee;
import org.bukkit.entity.Cat;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Enderman;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Fox;
import org.bukkit.entity.Ghast;
import org.bukkit.entity.Panda;
import org.bukkit.entity.Piglin;
import org.bukkit.entity.PolarBear;
import org.bukkit.entity.Pose;
import org.bukkit.entity.PufferFish;
import org.bukkit.entity.Shulker;
import org.bukkit.entity.Sniffer;
import org.bukkit.entity.Spellcaster;
import org.bukkit.entity.Strider;
import org.bukkit.entity.Vex;
import org.bukkit.entity.Wolf;
import org.jspecify.annotations.Nullable;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Catalog of all 37 semantic species traits, pet-template property mappings, and species-adaptive
 * sitting overlays built purely on Paper 26.3 entity APIs and {@link EntityStatePatch} native helpers.
 */
public final class SpeciesTraitCatalog {

    /** Semantic species animations and posture toggles applied through {@link EntityStatePatch.Builder}. */
    public enum PetTrait {
        ALLAY_DANCING("allay_dancing"),
        ARMADILLO_IDLE("armadillo_idle"),
        ARMADILLO_ROLLING("armadillo_rolling"),
        ARMADILLO_SCARED("armadillo_scared"),
        ARMADILLO_UNROLLING("armadillo_unrolling"),
        AXOLOTL_PLAY_DEAD("axolotl_play_dead"),
        BAT_HANGING("bat_hanging"),
        BEE_NECTAR("bee_nectar"),
        BLAZE_CHARGED("blaze_charged"),
        CAT_LYING("cat_lying"),
        CAT_HEAD_UP("cat_head_up"),
        CAT_STRETCH("cat_stretch"),
        CREAKING_ACTIVE("creaking_active"),
        CREEPER_POWERED("creeper_powered"),
        ENDERMAN_SCREAMING("enderman_screaming"),
        ENDERMAN_STARE("enderman_stare"),
        EVOKER_SPELL("evoker_spell"),
        FOX_SITTING("fox_sitting"),
        FOX_CROUCHING("fox_crouching"),
        FOX_INTERESTED("fox_interested"),
        FOX_POUNCING("fox_pouncing"),
        FOX_SLEEPING("fox_sleeping"),
        GHAST_CHARGING("ghast_charging"),
        PANDA_SITTING("panda_sitting"),
        PANDA_SNEEZING("panda_sneezing"),
        PANDA_ROLLING("panda_rolling"),
        PANDA_ON_BACK("panda_on_back"),
        PIGLIN_DANCING("piglin_dancing"),
        POLAR_BEAR_STANDING("polar_bear_standing"),
        PUFFERFISH_SEMI_PUFF("pufferfish_state=1"),
        PUFFERFISH_PUFF("pufferfish_puff"),
        SHULKER_PEEK("shulker_peek"),
        SHULKER_CLOSED("shulker_peek=closed"),
        SNIFFER_SNIFFING("sniffer_sniffing"),
        STRIDER_SHAKING("strider_shaking"),
        VEX_CHARGING("vex_charging"),
        WOLF_BEGGING("wolf_begging");

        private final String key;

        PetTrait(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    private static final Map<String, PetTrait> BY_KEY = buildTraitIndex();
    private static final Map<PetTrait, Set<EntityType>> ALLOWED_ENTITIES = buildAllowedEntities();
    private static final Map<String, String> NBT_ALIASES = Map.ofEntries(
            Map.entry("sheep-color", "Color"),
            Map.entry("sheep_color", "Color"),
            Map.entry("slime-size", "Size"),
            Map.entry("slime_size", "Size"),
            Map.entry("tamed", "Tamed"),
            Map.entry("sitting", "Sitting"),
            Map.entry("variant", "variant"),
            Map.entry("axolotl-variant", "Variant"),
            Map.entry("axolotl_variant", "Variant"),
            Map.entry("parrot-variant", "Variant"),
            Map.entry("parrot_variant", "Variant"),
            Map.entry("cat-variant", "variant"),
            Map.entry("cat_variant", "variant"),
            Map.entry("wolf-variant", "variant"),
            Map.entry("wolf_variant", "variant"),
            Map.entry("frog-variant", "variant"),
            Map.entry("frog_variant", "variant"),
            Map.entry("mooshroom-variant", "Type"),
            Map.entry("mooshroom_variant", "Type")
    );

    private SpeciesTraitCatalog() {}

    private static Map<String, PetTrait> buildTraitIndex() {
        Map<String, PetTrait> index = new HashMap<>(PetTrait.values().length * 3);
        for (PetTrait trait : PetTrait.values()) {
            index.put(trait.key, trait);
            index.put(trait.key.replace('_', '-'), trait);
        }
        registerTraitAliases(index);
        return Map.copyOf(index);
    }

    private static void registerTraitAliases(Map<String, PetTrait> index) {
        putAlias(index, "armadillo_state=idle", PetTrait.ARMADILLO_IDLE);
        putAlias(index, "armadillo_state=rolling", PetTrait.ARMADILLO_ROLLING);
        putAlias(index, "armadillo_state=scared", PetTrait.ARMADILLO_SCARED);
        putAlias(index, "armadillo_state=unrolling", PetTrait.ARMADILLO_UNROLLING);
        putAlias(index, "fox_flags=sitting", PetTrait.FOX_SITTING);
        putAlias(index, "fox_flags=crouching", PetTrait.FOX_CROUCHING);
        putAlias(index, "fox_flags=interested", PetTrait.FOX_INTERESTED);
        putAlias(index, "fox_flags=pouncing", PetTrait.FOX_POUNCING);
        putAlias(index, "fox_flags=sleeping", PetTrait.FOX_SLEEPING);
        putAlias(index, "panda_flags=sitting", PetTrait.PANDA_SITTING);
        putAlias(index, "panda_flags=sneeze", PetTrait.PANDA_SNEEZING);
        putAlias(index, "panda_flags=rolling", PetTrait.PANDA_ROLLING);
        putAlias(index, "panda_flags=on_back", PetTrait.PANDA_ON_BACK);
        putAlias(index, "creeper_charged", PetTrait.CREEPER_POWERED);
        putAlias(index, "sniffer_state=sniffing", PetTrait.SNIFFER_SNIFFING);
        putAlias(index, "pufferfish_state=2", PetTrait.PUFFERFISH_PUFF);
        putAlias(index, "shulker_peek=open", PetTrait.SHULKER_PEEK);
        putAlias(index, "shulker_peek=55", PetTrait.SHULKER_PEEK);
        putAlias(index, "shulker_peek=0", PetTrait.SHULKER_CLOSED);
        putAlias(index, "blaze_on_fire", PetTrait.BLAZE_CHARGED);
        putAlias(index, "bat_resting", PetTrait.BAT_HANGING);
    }

    private static void putAlias(Map<String, PetTrait> index, String key, PetTrait trait) {
        index.put(key, trait);
        index.put(key.replace('_', '-'), trait);
    }

    private static Map<PetTrait, Set<EntityType>> buildAllowedEntities() {
        EnumMap<PetTrait, Set<EntityType>> map = new EnumMap<>(PetTrait.class);
        putAll(map, EntityType.ALLAY, PetTrait.ALLAY_DANCING);
        putAll(map, EntityType.ARMADILLO, PetTrait.ARMADILLO_IDLE, PetTrait.ARMADILLO_ROLLING,
                PetTrait.ARMADILLO_SCARED, PetTrait.ARMADILLO_UNROLLING);
        putAll(map, EntityType.AXOLOTL, PetTrait.AXOLOTL_PLAY_DEAD);
        putAll(map, EntityType.BAT, PetTrait.BAT_HANGING);
        putAll(map, EntityType.BEE, PetTrait.BEE_NECTAR);
        putAll(map, EntityType.BLAZE, PetTrait.BLAZE_CHARGED);
        putAll(map, EntityType.CAT, PetTrait.CAT_LYING, PetTrait.CAT_HEAD_UP, PetTrait.CAT_STRETCH);
        putAll(map, EntityType.CREAKING, PetTrait.CREAKING_ACTIVE);
        putAll(map, EntityType.CREEPER, PetTrait.CREEPER_POWERED);
        putAll(map, EntityType.ENDERMAN, PetTrait.ENDERMAN_SCREAMING, PetTrait.ENDERMAN_STARE);
        map.put(PetTrait.EVOKER_SPELL, Set.of(EntityType.EVOKER, EntityType.ILLUSIONER));
        putAll(map, EntityType.FOX, PetTrait.FOX_SITTING, PetTrait.FOX_CROUCHING,
                PetTrait.FOX_INTERESTED, PetTrait.FOX_POUNCING, PetTrait.FOX_SLEEPING);
        putAll(map, EntityType.GHAST, PetTrait.GHAST_CHARGING);
        putAll(map, EntityType.PANDA, PetTrait.PANDA_SITTING, PetTrait.PANDA_SNEEZING,
                PetTrait.PANDA_ROLLING, PetTrait.PANDA_ON_BACK);
        putAll(map, EntityType.PIGLIN, PetTrait.PIGLIN_DANCING);
        putAll(map, EntityType.POLAR_BEAR, PetTrait.POLAR_BEAR_STANDING);
        putAll(map, EntityType.PUFFERFISH, PetTrait.PUFFERFISH_SEMI_PUFF, PetTrait.PUFFERFISH_PUFF);
        putAll(map, EntityType.SHULKER, PetTrait.SHULKER_PEEK, PetTrait.SHULKER_CLOSED);
        putAll(map, EntityType.SNIFFER, PetTrait.SNIFFER_SNIFFING);
        putAll(map, EntityType.STRIDER, PetTrait.STRIDER_SHAKING);
        putAll(map, EntityType.VEX, PetTrait.VEX_CHARGING);
        putAll(map, EntityType.WOLF, PetTrait.WOLF_BEGGING);
        return Map.copyOf(map);
    }

    private static void putAll(EnumMap<PetTrait, Set<EntityType>> map, EntityType type, PetTrait... traits) {
        Set<EntityType> singleton = Set.of(type);
        for (PetTrait trait : traits) {
            map.put(trait, singleton);
        }
    }

    /** Returns the set of entity types supporting {@code trait}, or {@code null} if unrestricted. */
    public static @Nullable Set<EntityType> allowedEntities(PetTrait trait) {
        return ALLOWED_ENTITIES.get(trait);
    }

    /** Returns {@code true} if {@code trait} is valid for {@code entityType}. */
    public static boolean supportsTrait(PetTrait trait, EntityType entityType) {
        Set<EntityType> allowed = ALLOWED_ENTITIES.get(trait);
        return allowed == null || allowed.contains(entityType);
    }

    /** Resolves a trait name case-insensitively (accepting underscores or hyphens), or {@code null}. */
    public static @Nullable PetTrait lookup(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return BY_KEY.get(raw.trim().toLowerCase(Locale.ROOT));
    }

    /** Applies a single semantic {@link PetTrait} onto {@code builder}. */
    public static void applyTrait(EntityStatePatch.Builder builder, PetTrait trait) {
        switch (trait) {
            case ALLAY_DANCING -> builder.configure(Allay.class, Allay::startDancing);
            case ARMADILLO_IDLE -> builder.armadilloState(Armadillo.State.IDLE);
            case ARMADILLO_ROLLING -> builder.armadilloState(Armadillo.State.ROLLING);
            case ARMADILLO_SCARED -> builder.armadilloState(Armadillo.State.SCARED);
            case ARMADILLO_UNROLLING -> builder.armadilloState(Armadillo.State.UNROLLING);
            case AXOLOTL_PLAY_DEAD -> builder.configure(Axolotl.class, a -> a.setPlayingDead(true));
            case BAT_HANGING -> builder.configure(Bat.class, b -> b.setAwake(false));
            case BEE_NECTAR -> builder.configure(Bee.class, b -> b.setHasNectar(true));
            case BLAZE_CHARGED -> builder.blazeCharged(true);
            case CAT_LYING -> builder.configure(Cat.class, c -> c.setLyingDown(true));
            case CAT_HEAD_UP -> builder.configure(Cat.class, c -> c.setHeadUp(true));
            case CAT_STRETCH -> builder.configure(Cat.class, c -> {
                c.setLyingDown(true);
                c.setHeadUp(true);
            });
            case CREAKING_ACTIVE -> builder.creakingActive(true);
            case CREEPER_POWERED -> builder.configure(Creeper.class, c -> c.setPowered(true));
            case ENDERMAN_SCREAMING -> builder.configure(Enderman.class, e -> e.setScreaming(true));
            case ENDERMAN_STARE -> builder.configure(Enderman.class, e -> e.setHasBeenStaredAt(true));
            case EVOKER_SPELL -> builder.configure(Spellcaster.class, s -> s.setSpell(Spellcaster.Spell.FANGS));
            case FOX_SITTING -> builder.configure(Fox.class, f -> f.setSitting(true));
            case FOX_CROUCHING -> builder.configure(Fox.class, f -> f.setCrouching(true));
            case FOX_INTERESTED -> builder.configure(Fox.class, f -> f.setInterested(true));
            case FOX_POUNCING -> builder.configure(Fox.class, f -> f.setLeaping(true));
            case FOX_SLEEPING -> builder.configure(Fox.class, f -> f.setSleeping(true));
            default -> applyAdditionalTrait(builder, trait);
        }
    }

    private static void applyAdditionalTrait(EntityStatePatch.Builder builder, PetTrait trait) {
        switch (trait) {
            case GHAST_CHARGING -> builder.configure(Ghast.class, g -> g.setCharging(true));
            case PANDA_SITTING -> builder.configure(Panda.class, p -> p.setSitting(true));
            case PANDA_SNEEZING -> builder.configure(Panda.class, p -> p.setSneezing(true));
            case PANDA_ROLLING -> builder.configure(Panda.class, p -> p.setRolling(true));
            case PANDA_ON_BACK -> builder.configure(Panda.class, p -> p.setOnBack(true));
            case PIGLIN_DANCING -> builder.configure(Piglin.class, p -> p.setDancing(true));
            case POLAR_BEAR_STANDING -> builder.configure(PolarBear.class, p -> p.setStanding(true));
            case PUFFERFISH_SEMI_PUFF -> builder.configure(PufferFish.class, p -> p.setPuffState(1));
            case PUFFERFISH_PUFF -> builder.configure(PufferFish.class, p -> p.setPuffState(2));
            case SHULKER_PEEK -> builder.configure(Shulker.class, s -> s.setPeek(0.55F));
            case SHULKER_CLOSED -> builder.configure(Shulker.class, s -> s.setPeek(0.0F));
            case SNIFFER_SNIFFING -> builder.pose(Pose.SNIFFING).configure(Sniffer.class, s -> s.setState(Sniffer.State.SNIFFING));
            case STRIDER_SHAKING -> builder.configure(Strider.class, s -> s.setShivering(true));
            case VEX_CHARGING -> builder.configure(Vex.class, v -> v.setCharging(true));
            case WOLF_BEGGING -> builder.configure(Wolf.class, w -> w.setInterested(true));
            default -> throw new IllegalStateException("Unhandled trait: " + trait);
        }
    }

    /** Translates template {@code appearance.properties} aliases into pure vanilla NBT entries. */
    public static void applyProperties(
            EntityStatePatch.Builder builder, EntityType entityType, Map<String, Object> properties
    ) {
        if (properties.isEmpty()) {
            return;
        }
        for (var entry : properties.entrySet()) {
            String rawKey = entry.getKey();
            Object value = entry.getValue();
            if (rawKey == null || value == null) {
                continue;
            }
            String lower = rawKey.trim().toLowerCase(Locale.ROOT);
            PetTrait trait = BY_KEY.get(lower);
            if (trait != null) {
                if (Boolean.TRUE.equals(value)) {
                    var allowed = allowedEntities(trait);
                    if (allowed != null && !allowed.contains(entityType)) throw new IllegalArgumentException(rawKey);
                    applyTrait(builder, trait);
                }
                continue;
            }
            if ("billboard".equals(lower) && EntityCapabilityTable.supportsDisplayTransform(entityType)) {
                continue;
            }
            if (variant(builder, entityType, lower, value)) continue;
            String nbtKey = NBT_ALIASES.getOrDefault(lower, rawKey);
            builder.nbt(nbtKey, value);
        }
    }

    /** Returns a species-adaptive sitting overlay modifier used during head mounts and shoulder perches. */
    public static @Nullable Consumer<EntityStatePatch.Builder> sittingOverlay(EntityType entityType) {
        if (EntityCapabilityTable.supportsTameableSit(entityType)) {
            return b -> b.sitting(true);
        }
        if (EntityCapabilityTable.supportsSittingPose(entityType)) {
            return b -> b.pose(Pose.SITTING);
        }
        return switch (entityType) {
            case FOX -> b -> applyTrait(b, PetTrait.FOX_SITTING);
            case PANDA -> b -> applyTrait(b, PetTrait.PANDA_SITTING);
            case BAT -> b -> applyTrait(b, PetTrait.BAT_HANGING);
            case ARMADILLO -> b -> applyTrait(b, PetTrait.ARMADILLO_SCARED);
            default -> null;
        };
    }

    private static boolean variant(EntityStatePatch.Builder b, EntityType type, String key, Object raw) {
        String value = raw.toString().toUpperCase(Locale.ROOT).replace('-', '_');
        switch (key.replace('_', '-')) {
            case "collar-color" -> {
                var color = DyeColor.valueOf(value);
                if (type == EntityType.WOLF) b.configure(Wolf.class, wolf -> wolf.setCollarColor(color));
                else if (type == EntityType.CAT) b.configure(Cat.class, cat -> cat.setCollarColor(color));
                else throw new IllegalArgumentException(type + " cannot wear a collar");
            }
            case "fox-type" -> {
                if (type != EntityType.FOX) throw new IllegalArgumentException(type + " does not support fox-type");
                var variant = Fox.Type.valueOf(value);
                b.configure(Fox.class, fox -> fox.setFoxType(variant));
            }
            case "rabbit-type" -> {
                if (type != EntityType.RABBIT) throw new IllegalArgumentException(type + " does not support rabbit-type");
                var variant = Rabbit.Type.valueOf(value);
                b.configure(Rabbit.class, rabbit -> rabbit.setRabbitType(variant));
            }
            case "llama-color" -> {
                if (type != EntityType.LLAMA && type != EntityType.TRADER_LLAMA) {
                    throw new IllegalArgumentException(type + " does not support llama-color");
                }
                var color = Llama.Color.valueOf(value);
                b.configure(Llama.class, llama -> llama.setColor(color));
            }
            case "horse-style" -> {
                if (type != EntityType.HORSE) throw new IllegalArgumentException(type + " does not support horse-style");
                var style = Horse.Style.valueOf(value);
                b.configure(Horse.class, horse -> horse.setStyle(style));
            }
            default -> { return false; }
        }
        return true;
    }

    public static @Nullable PetTrait poseTrait(EntityType type, @Nullable Pose pose) {
        if (pose == Pose.SITTING && type == EntityType.FOX) return PetTrait.FOX_SITTING;
        if (pose == Pose.SITTING && type == EntityType.PANDA) return PetTrait.PANDA_SITTING;
        if (pose != Pose.SLEEPING) return null;
        return switch (type) {
            case CAT -> PetTrait.CAT_LYING;
            case AXOLOTL -> PetTrait.AXOLOTL_PLAY_DEAD;
            case BAT -> PetTrait.BAT_HANGING;
            case FOX -> PetTrait.FOX_SLEEPING;
            case PANDA -> PetTrait.PANDA_ON_BACK;
            default -> null;
        };
    }
}
