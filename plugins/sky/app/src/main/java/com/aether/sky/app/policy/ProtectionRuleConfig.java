package com.aether.sky.app.policy;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Reloadable configuration mapping block, item, entity, and custom targets to permission keys. */
public record ProtectionRuleConfig(Defaults defaults, Map<ActionSlot, List<TargetRule>> rules) {

    /** Categorized action slot evaluated by protection listeners and SPI bridges. */
    public enum ActionSlot {
        BREAK("break", true),
        PLACE("place", true),
        INTERACT_BLOCK("interact-block", true),
        PHYSICAL("physical", true),
        USE_ITEM("use-item", false),
        INTERACT_ENTITY("interact-entity", false),
        DAMAGE_ENTITY("damage-entity", false),
        OPEN_CONTAINER("open-container", false);

        private final String yamlKey;
        private final boolean blockTarget;

        ActionSlot(String yamlKey, boolean blockTarget) {
            this.yamlKey = yamlKey;
            this.blockTarget = blockTarget;
        }

        public String yamlKey() { return yamlKey; }
        public boolean isBlockTarget() { return blockTarget; }
    }

    /** Primary permission key plus optional secondary permission key required jointly. */
    public record FlagPair(String primary, @Nullable String secondary) {
        public FlagPair {
            Objects.requireNonNull(primary, "primary");
        }

        public static FlagPair of(String primary) {
            return new FlagPair(primary, null);
        }

        public static FlagPair of(String primary, String secondary) {
            return new FlagPair(primary, Objects.requireNonNull(secondary, "secondary"));
        }
    }

    /** Single ordered rule routing matched targets to a {@link FlagPair} and optional physical environment rule. */
    public record TargetRule(List<String> targets, FlagPair permission, @Nullable String rule) {
        public TargetRule {
            targets = List.copyOf(Objects.requireNonNull(targets, "targets"));
            Objects.requireNonNull(permission, "permission");
        }
    }

    /** Default fallback permissions for vanilla actions when no explicit rule matches. */
    public record VanillaDefaults(
            FlagPair breakBlock,
            FlagPair placeBlock,
            FlagPair interactBlock,
            FlagPair physical,
            FlagPair interactEntity,
            FlagPair damageEntity,
            FlagPair openContainer
    ) {
        public static final VanillaDefaults STANDARD = new VanillaDefaults(
                FlagPair.of("break"), FlagPair.of("place"), FlagPair.of("interact"), FlagPair.of("button"),
                FlagPair.of("interact"), FlagPair.of("damage_entity"), FlagPair.of("container"));
    }

    /** Default permissions for platform custom-block and furniture protection actions. */
    public record CustomDefaults(
            FlagPair customBlockPlace,
            FlagPair customBlockBreak,
            FlagPair customBlockInteract,
            FlagPair furniturePlace,
            FlagPair furnitureBreak,
            FlagPair furnitureInteract
    ) {
        public static final CustomDefaults STANDARD = new CustomDefaults(
                FlagPair.of("place", "custom"), FlagPair.of("break", "custom"), FlagPair.of("custom"),
                FlagPair.of("place", "furniture"), FlagPair.of("break", "furniture"), FlagPair.of("furniture"));
    }

    /** Grouped fallback defaults for vanilla and custom-content protection actions. */
    public record Defaults(VanillaDefaults vanilla, CustomDefaults custom) {
        public static final Defaults STANDARD = new Defaults(VanillaDefaults.STANDARD, CustomDefaults.STANDARD);
    }

    private static final YamlCodec<FlagPair> FLAG_PAIR_CODEC = YamlCodec.either(
            node -> node instanceof YamlNode.Scalar,
            YamlCodec.NON_BLANK_STRING.map(s -> FlagPair.of(s.strip())),
            YamlCodec.listOf(YamlCodec.NON_BLANK_STRING).flatMap((list, node, diag) -> {
                if (list.isEmpty() || list.size() > 2) {
                    diag.error(node.span(), node.path(), "Expected 1 or 2 permission keys");
                    return null;
                }
                return list.size() == 1 ? FlagPair.of(list.getFirst().strip())
                        : FlagPair.of(list.get(0).strip(), list.get(1).strip());
            })
    );

    private static YamlCodec<TargetRule> targetRuleCodec(ActionSlot slot) {
        return YamlCodec.mapping("Expected protection target rule", r -> {
            List<String> targets = r.req("targets", YamlCodec.STRING_LIST);
            FlagPair perm = r.req("permission", FLAG_PAIR_CODEC);
            String rule = r.optNullable("rule", YamlCodec.NON_BLANK_STRING);
            if (rule != null && slot != ActionSlot.PHYSICAL) {
                r.diagnostics().error(r.mapping().span(), r.mapping().path() + ".rule",
                        "Environment 'rule' is only supported in the 'physical' slot");
                return null;
            }
            return (targets == null || perm == null) ? null : new TargetRule(targets, perm, rule);
        });
    }

    private static final YamlCodec<Defaults> DEFAULTS_CODEC = YamlCodec.mapping("Expected defaults mapping", r -> {
        VanillaDefaults vanilla = new VanillaDefaults(
                r.opt("break", FLAG_PAIR_CODEC, VanillaDefaults.STANDARD.breakBlock()),
                r.opt("place", FLAG_PAIR_CODEC, VanillaDefaults.STANDARD.placeBlock()),
                r.opt("interact-block", FLAG_PAIR_CODEC, VanillaDefaults.STANDARD.interactBlock()),
                r.opt("physical", FLAG_PAIR_CODEC, VanillaDefaults.STANDARD.physical()),
                r.opt("interact-entity", FLAG_PAIR_CODEC, VanillaDefaults.STANDARD.interactEntity()),
                r.opt("damage-entity", FLAG_PAIR_CODEC, VanillaDefaults.STANDARD.damageEntity()),
                r.opt("open-container", FLAG_PAIR_CODEC, VanillaDefaults.STANDARD.openContainer())
        );
        CustomDefaults custom = new CustomDefaults(
                r.opt("custom-block-place", FLAG_PAIR_CODEC, CustomDefaults.STANDARD.customBlockPlace()),
                r.opt("custom-block-break", FLAG_PAIR_CODEC, CustomDefaults.STANDARD.customBlockBreak()),
                r.opt("custom-block-interact", FLAG_PAIR_CODEC, CustomDefaults.STANDARD.customBlockInteract()),
                r.opt("furniture-place", FLAG_PAIR_CODEC, CustomDefaults.STANDARD.furniturePlace()),
                r.opt("furniture-break", FLAG_PAIR_CODEC, CustomDefaults.STANDARD.furnitureBreak()),
                r.opt("furniture-interact", FLAG_PAIR_CODEC, CustomDefaults.STANDARD.furnitureInteract())
        );
        return new Defaults(vanilla, custom);
    });

    public ProtectionRuleConfig {
        Objects.requireNonNull(defaults, "defaults");
        EnumMap<ActionSlot, List<TargetRule>> copy = new EnumMap<>(ActionSlot.class);
        for (ActionSlot slot : ActionSlot.values()) {
            List<TargetRule> list = rules.get(slot);
            copy.put(slot, list == null ? List.of() : List.copyOf(list));
        }
        rules = Collections.unmodifiableMap(copy);
    }

    public List<TargetRule> rulesFor(ActionSlot slot) {
        return rules.getOrDefault(slot, List.of());
    }

    /** Creates the built-in default rule set matching standard Sky block, item, and entity protections. */
    public static ProtectionRuleConfig standard() {
        EnumMap<ActionSlot, List<TargetRule>> map = new EnumMap<>(ActionSlot.class);
        map.put(ActionSlot.BREAK, List.of(
                new TargetRule(List.of("SPAWNER", "TRIAL_SPAWNER"), FlagPair.of("spawner"), null),
                new TargetRule(List.of("BEACON"), FlagPair.of("beacon"), null),
                new TargetRule(List.of("HOPPER"), FlagPair.of("hopper"), null)));
        map.put(ActionSlot.PLACE, List.of());
        map.put(ActionSlot.INTERACT_BLOCK, List.of(
                new TargetRule(List.of("DRAGON_EGG"), FlagPair.of("dragon_egg"), null),
                new TargetRule(List.of("*_SIGN"), FlagPair.of("sign"), null),
                new TargetRule(List.of("*_BUTTON", "*_PRESSURE_PLATE", "LEVER"), FlagPair.of("button"), null),
                new TargetRule(List.of("REPEATER", "COMPARATOR", "REDSTONE_WIRE", "DAYLIGHT_DETECTOR"), FlagPair.of("redstone"), null),
                new TargetRule(List.of("*SHULKER_BOX", "*CHEST", "*FURNACE", "BARREL", "HOPPER", "DISPENSER",
                        "DROPPER", "SMOKER", "BREWING_STAND", "CRAFTER", "CHISELED_BOOKSHELF",
                        "DECORATED_POT", "LECTERN", "JUKEBOX", "*CAMPFIRE"), FlagPair.of("container"), null),
                new TargetRule(List.of("*_DOOR", "*_TRAPDOOR", "*_FENCE_GATE"), FlagPair.of("door"), null)));
        map.put(ActionSlot.PHYSICAL, List.of(
                new TargetRule(List.of("FARMLAND", "TURTLE_EGG"), FlagPair.of("farmland"), "trample")));
        map.put(ActionSlot.USE_ITEM, List.of(
                new TargetRule(List.of("*_SPAWN_EGG"), FlagPair.of("egg"), null),
                new TargetRule(List.of("LEAD"), FlagPair.of("leash"), null)));
        map.put(ActionSlot.INTERACT_ENTITY, List.of(
                new TargetRule(List.of("@villager"), FlagPair.of("trade"), null),
                new TargetRule(List.of("@vehicle"), FlagPair.of("vehicle"), null)));
        map.put(ActionSlot.DAMAGE_ENTITY, List.of(
                new TargetRule(List.of("@hanging"), FlagPair.of("entity_break"), null)));
        map.put(ActionSlot.OPEN_CONTAINER, List.of(
                new TargetRule(List.of("@villager"), FlagPair.of("trade"), null)));
        return new ProtectionRuleConfig(Defaults.STANDARD, map);
    }

    /** Decodes a {@code protection.yml} root section with full diagnostics. */
    public static @Nullable ProtectionRuleConfig parse(YamlSection root, ConfigDiagnostics diag) {
        ProtectionRuleConfig base = standard();
        YamlCodec<ProtectionRuleConfig> codec = YamlCodec.mapping("Expected protection rules mapping", r -> {
            Defaults defs = r.opt("defaults", DEFAULTS_CODEC, base.defaults());
            EnumMap<ActionSlot, List<TargetRule>> parsed = new EnumMap<>(ActionSlot.class);
            for (ActionSlot slot : ActionSlot.values()) {
                List<TargetRule> slotRules = r.opt(slot.yamlKey(), YamlCodec.listOf(targetRuleCodec(slot)), base.rulesFor(slot));
                parsed.put(slot, slotRules);
            }
            return r.hasErrors() ? null : new ProtectionRuleConfig(defs, parsed);
        });
        return codec.decode(root.asNode(), diag);
    }
}
