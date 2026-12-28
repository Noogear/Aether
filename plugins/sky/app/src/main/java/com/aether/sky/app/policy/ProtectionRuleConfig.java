package com.aether.sky.app.policy;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Reloadable configuration mapping block, item, entity, and custom targets to permission keys. */
public record ProtectionRuleConfig(Defaults defaults, Map<ActionSlot, List<TargetRule>> rules) {

    /** Matches arbitrary {@code *} wildcards in linear time without regex allocation. */
    public static boolean matchesGlob(String value, String pattern) {
        int v = 0, p = 0, star = -1, match = 0;
        int vLen = value.length(), pLen = pattern.length();
        while (v < vLen) {
            if (p < pLen && pattern.charAt(p) == value.charAt(v)) {
                v++;
                p++;
            } else if (p < pLen && pattern.charAt(p) == '*') {
                star = p++;
                match = v;
            } else if (star >= 0) {
                p = star + 1;
                v = ++match;
            } else {
                return false;
            }
        }
        while (p < pLen && pattern.charAt(p) == '*') p++;
        return p == pLen;
    }

    /** Joint permissions and the physical environment constraint for the same matched target. */
    public record FlagPair(String primary, @Nullable String secondary, @Nullable String rule) {
        public FlagPair {
            Objects.requireNonNull(primary, "primary");
        }

        public static FlagPair of(String primary) {
            return new FlagPair(primary, null, null);
        }

        public static FlagPair of(String primary, String secondary) {
            return new FlagPair(primary, Objects.requireNonNull(secondary, "secondary"), null);
        }
    }

    /** Single ordered rule routing matched targets to a {@link FlagPair} and optional physical environment rule. */
    public record TargetRule(List<String> targets, FlagPair permission) {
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
    ) {}

    /** Default permissions for platform custom-block and furniture protection actions. */
    public record CustomDefaults(
            FlagPair customBlockPlace,
            FlagPair customBlockBreak,
            FlagPair customBlockInteract,
            FlagPair furniturePlace,
            FlagPair furnitureBreak,
            FlagPair furnitureInteract
    ) {}

    /** Grouped fallback defaults for vanilla and custom-content protection actions. */
    public record Defaults(VanillaDefaults vanilla, CustomDefaults custom) {}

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
            if (targets == null || perm == null) return null;
            return new TargetRule(targets, rule == null ? perm : new FlagPair(perm.primary(), perm.secondary(), rule));
        });
    }

    private static final YamlSection BUNDLED = YamlLoader.loadResource(ProtectionRuleConfig.class, "/protection.yml");
    private static final Map<String, FlagPair> FALLBACK =
            YamlCodec.mapOf(FLAG_PAIR_CODEC).decodeOrThrow(BUNDLED.section("defaults"));

    private static Defaults defaults(Map<String, FlagPair> overrides) {
        java.util.function.Function<String, FlagPair> pair = key ->
                Objects.requireNonNull(overrides.getOrDefault(key, FALLBACK.get(key)), key);
        return new Defaults(new VanillaDefaults(
                pair.apply("break"), pair.apply("place"), pair.apply("interact-block"), pair.apply("physical"),
                pair.apply("interact-entity"), pair.apply("damage-entity"), pair.apply("open-container")),
                new CustomDefaults(pair.apply("custom-block-place"), pair.apply("custom-block-break"),
                        pair.apply("custom-block-interact"), pair.apply("furniture-place"),
                        pair.apply("furniture-break"), pair.apply("furniture-interact")));
    }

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

    private static final ProtectionRuleConfig STANDARD = loadDefaults();

    private static ProtectionRuleConfig loadDefaults() {
        var diag = new ConfigDiagnostics();
        var rules = parse(BUNDLED, diag, Map.of());
        diag.throwIfErrors("protection.yml");
        return Objects.requireNonNull(rules);
    }

    public static ProtectionRuleConfig standard() { return STANDARD; }

    /** Decodes a {@code protection.yml} root section with full diagnostics. */
    public static @Nullable ProtectionRuleConfig parse(YamlSection root, ConfigDiagnostics diag) {
        return parse(root, diag, STANDARD.rules());
    }

    private static @Nullable ProtectionRuleConfig parse(
            YamlSection root, ConfigDiagnostics diag, Map<ActionSlot, List<TargetRule>> base
    ) {
        YamlCodec<ProtectionRuleConfig> codec = YamlCodec.mapping("Expected protection rules mapping", r -> {
            var overrides = r.opt("defaults", YamlCodec.mapOf(FLAG_PAIR_CODEC), Map.<String, FlagPair>of());
            for (String key : overrides.keySet()) {
                if (!FALLBACK.containsKey(key)) diag.error(root, "defaults." + key, "Unknown protection action");
            }
            EnumMap<ActionSlot, List<TargetRule>> parsed = new EnumMap<>(ActionSlot.class);
            for (ActionSlot slot : ActionSlot.values()) {
                parsed.put(slot, r.opt(slot.yamlKey(), YamlCodec.listOf(targetRuleCodec(slot)), base.getOrDefault(slot, List.of())));
            }
            for (ActionSlot slot : ActionSlot.values()) {
                var disabled = r.opt("disabled-" + slot.yamlKey(), YamlCodec.STRING_LIST, List.<String>of());
                if (disabled.isEmpty()) continue;
                // Hits and tags share a first-match table, so both exemption lists must precede normal hits.
                var destination = slot == ActionSlot.PROJECTILE_TAGS ? ActionSlot.PROJECTILE_HITS : slot;
                var combined = new java.util.ArrayList<>(parsed.get(destination));
                combined.addFirst(new TargetRule(disabled, FlagPair.of("none")));
                parsed.put(destination, combined);
            }
            return r.hasErrors() ? null : new ProtectionRuleConfig(defaults(overrides), parsed);
        });
        return codec.decode(root, diag);
    }
}
