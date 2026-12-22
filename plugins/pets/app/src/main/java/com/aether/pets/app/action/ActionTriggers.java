package com.aether.pets.app.action;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.contract.ZeroAlloc;
import com.aether.engine.item.ItemMatcher;
import com.aether.pets.app.appearance.PetTemplateLoader;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Immutable configuration decoded from {@code actions/triggers.yml}: global scaling, idle pools,
 * 6-tier interaction rules, sustained/impulse owner reactions, and species action routing tables.
 */
public record ActionTriggers(
        GlobalSettings global,
        IdleTriggers idle,
        InteractionTriggers interaction,
        ReactionsConfig reactions,
        Map<String, Map<EntityType, WeightedPool>> speciesRoutes
) {
    /** Default empty trigger configuration matching safe disabled defaults. */
    public static final ActionTriggers DEFAULT = new ActionTriggers(
            GlobalSettings.DEFAULT, IdleTriggers.DEFAULT, InteractionTriggers.DEFAULT, ReactionsConfig.DEFAULT, Map.of()
    );

    /** Continuous owner posture/movement states driving sustained pet reactions. */
    public enum SustainedKind { SLEEP, GLIDE, SWIM, SPRINT, SNEAK, RIDE }

    /** Weighted random pool of action IDs decoded from single strings or {@code "id:weight"} lists. */
    public static final class WeightedPool {
        public static final WeightedPool EMPTY = new WeightedPool(new String[0], new double[0], 0.0D);

        private final String[] ids;
        private final double[] cumulative;
        private final double total;

        private WeightedPool(String[] ids, double[] cumulative, double total) {
            this.ids = ids;
            this.cumulative = cumulative;
            this.total = total;
        }

        public static WeightedPool ofSingle(@Nullable String id) {
            return (id == null || id.isBlank()) ? EMPTY : new WeightedPool(new String[]{id.trim().toLowerCase(Locale.ROOT)}, new double[]{1.0D}, 1.0D);
        }

        public static WeightedPool parseNode(@Nullable YamlNode node) {
            if (node == null) {
                return EMPTY;
            }
            if (node instanceof YamlNode.Scalar scalar) {
                return parseList(List.of(scalar.asString()));
            }
            if (node instanceof YamlNode.Seq seq) {
                List<String> items = new ArrayList<>(seq.size());
                for (int i = 0, n = seq.size(); i < n; i++) {
                    if (seq.get(i) instanceof YamlNode.Scalar s) {
                        items.add(s.asString());
                    }
                }
                return parseList(items);
            }
            return EMPTY;
        }

        public static WeightedPool parseList(List<String> rawEntries) {
            if (rawEntries.isEmpty()) {
                return EMPTY;
            }
            String[] idBuf = new String[rawEntries.size()];
            double[] cumBuf = new double[rawEntries.size()];
            int count = 0;
            double sum = 0.0D;
            for (String raw : rawEntries) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                String trimmed = raw.trim();
                int colon = trimmed.lastIndexOf(':');
                String id = trimmed;
                double weight = 1.0D;
                if (colon > 0 && colon < trimmed.length() - 1) {
                    try {
                        weight = Double.parseDouble(trimmed.substring(colon + 1).trim());
                        id = trimmed.substring(0, colon).trim();
                    } catch (NumberFormatException ignored) {
                        weight = 1.0D;
                    }
                }
                if (!id.isEmpty() && weight > 0.0D) {
                    idBuf[count] = id.toLowerCase(Locale.ROOT);
                    sum += weight;
                    cumBuf[count] = sum;
                    count++;
                }
            }
            if (count == 0) {
                return EMPTY;
            }
            return new WeightedPool(java.util.Arrays.copyOf(idBuf, count), java.util.Arrays.copyOf(cumBuf, count), sum);
        }

        public boolean isEmpty() { return ids.length == 0; }
        public int size() { return ids.length; }

        /** Selects an action ID proportionally by weight without heap allocation. */
        @ZeroAlloc
        public @Nullable String pick(ThreadLocalRandom rng) {
            int n = ids.length;
            if (n == 0) {
                return null;
            }
            if (n == 1) {
                return ids[0];
            }
            double target = rng.nextDouble() * total;
            for (int i = 0; i < n; i++) {
                if (target <= cumulative[i]) {
                    return ids[i];
                }
            }
            return ids[n - 1];
        }
    }

    /** Global sound/particle enable toggles and intensity multipliers. */
    public record GlobalSettings(
            boolean soundEnabled, float soundVolumeScale, boolean particleEnabled, float particleCountScale
    ) {
        public static final GlobalSettings DEFAULT = new GlobalSettings(true, 1.0F, true, 1.0F);
    }

    /** Automatic owner standstill idle scheduling parameters. */
    public record IdleTriggers(
            boolean enabled, int delayTicks, int attemptIntervalTicks, double chance, WeightedPool defaultActions
    ) {
        public static final IdleTriggers DEFAULT = new IdleTriggers(true, 100, 120, 1.0D, WeightedPool.EMPTY);
    }

    /** Cooldown-gated click trigger rule. */
    public record ClickTrigger(boolean enabled, long cooldownMs, WeightedPool actions) {
        public static final ClickTrigger DISABLED = new ClickTrigger(false, 1_000L, WeightedPool.EMPTY);
    }

    /** Owner feeding trigger with compiled {@link ItemMatcher} food predicate. */
    public record FeedTrigger(
            boolean enabled, long cooldownMs, boolean consumeItem, WeightedPool actions, @Nullable ItemMatcher matcher
    ) {
        public static final FeedTrigger DISABLED = new FeedTrigger(false, 1_000L, false, WeightedPool.EMPTY, null);
    }

    /** Grouped 6-tier interaction action triggers. */
    public record InteractionTriggers(
            ClickTrigger petting, ClickTrigger nonOwner, FeedTrigger feed,
            ClickTrigger leftClick, ClickTrigger shiftLeftClick
    ) {
        public static final InteractionTriggers DEFAULT = new InteractionTriggers(
                ClickTrigger.DISABLED, ClickTrigger.DISABLED, FeedTrigger.DISABLED,
                ClickTrigger.DISABLED, ClickTrigger.DISABLED
        );
    }

    /** Hold-time rule for a sustained owner state reaction. */
    public record SustainedRule(boolean enabled, int holdTicks, WeightedPool actions) {
        public static final SustainedRule DISABLED = new SustainedRule(false, 10, WeightedPool.EMPTY);
    }

    /** Threshold and cooldown configuration for one-shot impulse reactions. */
    public record ImpulseRule(
            boolean enabled, double threshold, int windowTicks, int cooldownTicks, boolean flag, WeightedPool actions
    ) {
        public static final ImpulseRule DISABLED = new ImpulseRule(false, 0.0D, 18, 30, false, WeightedPool.EMPTY);
    }

    /** Impulse trigger rules covering hurt, attack, consume, jump, nod, and shake. */
    public record ImpulseRules(
            ImpulseRule hurt, ImpulseRule attack, ImpulseRule consume,
            ImpulseRule jump, ImpulseRule nod, ImpulseRule shake
    ) {
        public static final ImpulseRules DEFAULT = new ImpulseRules(
                ImpulseRule.DISABLED, ImpulseRule.DISABLED, ImpulseRule.DISABLED,
                ImpulseRule.DISABLED, ImpulseRule.DISABLED, ImpulseRule.DISABLED
        );
    }

    /** Combined sustained and impulse owner reaction settings. */
    public record ReactionsConfig(
            boolean enabled, Map<SustainedKind, SustainedRule> sustained, ImpulseRules impulses
    ) {
        public static final ReactionsConfig DEFAULT = new ReactionsConfig(true, Map.of(), ImpulseRules.DEFAULT);

        public SustainedRule sustained(SustainedKind kind) {
            return sustained.getOrDefault(kind, SustainedRule.DISABLED);
        }
    }

    private static final List<String> DEFAULT_FOODS = List.of(
            "SWEET_BERRIES", "GLOW_BERRIES", "COOKIE", "APPLE", "GOLDEN_APPLE", "GOLDEN_CARROT",
            "CARROT", "MELON_SLICE", "COOKED_BEEF", "COOKED_COD", "COOKED_SALMON", "BONE",
            "WHEAT", "SUGAR", "CAKE"
    );

    public static final YamlCodec<ActionTriggers> CODEC = YamlCodec.mapping(
            "Expected YAML mapping for triggers.yml", ActionTriggers::decode
    );

    /** Resolves a routed action ID via {@code species-routes}, falling back to {@code requestedId}. */
    public String resolveRoute(String requestedId, EntityType entityType, ThreadLocalRandom rng) {
        String key = requestedId.toLowerCase(Locale.ROOT);
        Map<EntityType, WeightedPool> table = speciesRoutes.get(key);
        if (table == null) {
            return key;
        }
        WeightedPool pool = table.get(entityType);
        String picked = pool != null ? pool.pick(rng) : null;
        return picked != null ? picked : key;
    }

    private static ActionTriggers decode(YamlFieldReader r) {
        GlobalSettings global = decodeGlobal(r.optMapping("global"), r.diagnostics());
        IdleTriggers idle = decodeIdle(r.optMapping("idle"), r.diagnostics());
        InteractionTriggers interact = decodeInteractions(r.optMapping("interaction"), r.diagnostics());
        ReactionsConfig reactions = decodeReactions(r.optMapping("reactions"), r.diagnostics());
        Map<String, Map<EntityType, WeightedPool>> routes = decodeSpeciesRoutes(r.optMapping("species-routes"));
        r.warnUnknownKeys();
        return new ActionTriggers(global, idle, interact, reactions, routes);
    }

    private static GlobalSettings decodeGlobal(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null) return GlobalSettings.DEFAULT;
        YamlFieldReader r = node.reader(diag);
        GlobalSettings out = new GlobalSettings(
                r.opt("sound-enabled", YamlCodec.BOOL, true),
                r.opt("sound-volume-scale", YamlCodec.floatRange(0.0F, 4.0F), 1.0F),
                r.opt("particle-enabled", YamlCodec.BOOL, true),
                r.opt("particle-count-scale", YamlCodec.floatRange(0.0F, 5.0F), 1.0F)
        );
        r.warnUnknownKeys();
        return out;
    }

    private static IdleTriggers decodeIdle(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null) return IdleTriggers.DEFAULT;
        YamlFieldReader r = node.reader(diag);
        IdleTriggers out = new IdleTriggers(
                r.opt("enabled", YamlCodec.BOOL, true),
                r.opt("delay-ticks", YamlCodec.intRange(1, 12_000), 100),
                r.opt("attempt-interval-ticks", YamlCodec.intRange(1, 12_000), 120),
                r.opt("chance", YamlCodec.doubleRange(0.0D, 1.0D), 1.0D),
                WeightedPool.parseNode(r.node("default-actions"))
        );
        r.warnUnknownKeys();
        return out;
    }

    private static InteractionTriggers decodeInteractions(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null) return InteractionTriggers.DEFAULT;
        YamlFieldReader r = node.reader(diag);
        InteractionTriggers out = new InteractionTriggers(
                decodeClick(r.optMapping("petting"), diag),
                decodeClick(r.optMapping("non-owner"), diag),
                decodeFeed(r.optMapping("feed"), diag),
                decodeClick(r.optMapping("left-click"), diag),
                decodeClick(r.optMapping("shift-left-click"), diag)
        );
        r.warnUnknownKeys();
        return out;
    }

    private static ClickTrigger decodeClick(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null) return ClickTrigger.DISABLED;
        YamlFieldReader r = node.reader(diag);
        ClickTrigger out = new ClickTrigger(
                r.opt("enabled", YamlCodec.BOOL, false),
                r.opt("cooldown-ms", YamlCodec.longRange(0L, 60_000L), 1_000L),
                WeightedPool.parseNode(r.node("actions"))
        );
        r.warnUnknownKeys();
        return out;
    }

    private static FeedTrigger decodeFeed(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null) return FeedTrigger.DISABLED;
        YamlFieldReader r = node.reader(diag);
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, false);
        long cd = r.opt("cooldown-ms", YamlCodec.longRange(0L, 60_000L), 1_000L);
        boolean consume = r.opt("consume-item", YamlCodec.BOOL, false);
        WeightedPool pool = WeightedPool.parseNode(r.node("actions"));
        List<String> rawItems = r.opt("items", YamlCodec.STRING_LIST, List.of());
        r.warnUnknownKeys();
        return new FeedTrigger(enabled, cd, consume, pool, compileFoodMatcher(rawItems.isEmpty() ? DEFAULT_FOODS : rawItems));
    }

    private static @Nullable ItemMatcher compileFoodMatcher(List<String> tokens) {
        List<ItemMatcher> list = new ArrayList<>(tokens.size());
        for (String raw : tokens) {
            Material mat = Material.matchMaterial(raw.trim());
            if (mat != null) {
                list.add(ItemMatcher.material(mat));
            }
        }
        return switch (list.size()) {
            case 0 -> null;
            case 1 -> list.getFirst();
            default -> ItemMatcher.anyOf(list.toArray(ItemMatcher[]::new));
        };
    }

    private static ReactionsConfig decodeReactions(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null) return ReactionsConfig.DEFAULT;
        YamlFieldReader r = node.reader(diag);
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, true);
        Map<SustainedKind, SustainedRule> sustained = decodeSustained(r.optMapping("sustained"), diag);
        ImpulseRules impulses = decodeImpulses(r.optMapping("impulses"), diag);
        r.warnUnknownKeys();
        return new ReactionsConfig(enabled, sustained, impulses);
    }

    private static Map<SustainedKind, SustainedRule> decodeSustained(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null) return Map.of();
        EnumMap<SustainedKind, SustainedRule> map = new EnumMap<>(SustainedKind.class);
        YamlFieldReader parentReader = node.reader(diag);
        for (SustainedKind kind : SustainedKind.values()) {
            YamlNode.Mapping m = parentReader.optMapping(kind.name().toLowerCase(Locale.ROOT));
            if (m != null) {
                YamlFieldReader r = m.reader(diag);
                map.put(kind, new SustainedRule(
                        r.opt("enabled", YamlCodec.BOOL, true),
                        r.opt("hold-ticks", YamlCodec.intRange(1, 200), 10),
                        WeightedPool.parseNode(r.node("actions"))
                ));
                r.warnUnknownKeys();
            }
        }
        parentReader.warnUnknownKeys();
        return map.isEmpty() ? Map.of() : Collections.unmodifiableMap(map);
    }

    private static ImpulseRules decodeImpulses(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null) return ImpulseRules.DEFAULT;
        YamlFieldReader r = node.reader(diag);
        ImpulseRules out = new ImpulseRules(
                decodeImpulse(r.optMapping("hurt"), "min-damage", null, 0.5D, 30, diag),
                decodeImpulse(r.optMapping("attack"), null, "include-swing", 0.0D, 30, diag),
                decodeImpulse(r.optMapping("consume"), null, null, 0.0D, 30, diag),
                decodeImpulse(r.optMapping("jump"), null, "ignore-while-sneaking", 0.0D, 30, diag),
                decodeImpulse(r.optMapping("gesture-nod"), "min-delta-deg", null, 10.0D, 50, diag),
                decodeImpulse(r.optMapping("gesture-shake"), "min-delta-deg", null, 18.0D, 50, diag)
        );
        r.warnUnknownKeys();
        return out;
    }

    private static ImpulseRule decodeImpulse(
            YamlNode.@Nullable Mapping node, @Nullable String thresholdKey, @Nullable String flagKey,
            double defaultThreshold, int defaultCd, ConfigDiagnostics diag
    ) {
        if (node == null) return ImpulseRule.DISABLED;
        YamlFieldReader r = node.reader(diag);
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, false);
        double threshold = thresholdKey != null ? r.opt(thresholdKey, YamlCodec.DOUBLE, defaultThreshold) : 0.0D;
        boolean flag = flagKey != null && r.opt(flagKey, YamlCodec.BOOL, false);
        int window = r.opt("window-ticks", YamlCodec.intRange(4, 200), 18);
        int cd = r.opt("cooldown-ticks", YamlCodec.intRange(0, 1_200), defaultCd);
        WeightedPool actions = WeightedPool.parseNode(r.node("actions"));
        r.warnUnknownKeys();
        return new ImpulseRule(enabled, threshold, window, cd, flag, actions);
    }

    private static Map<String, Map<EntityType, WeightedPool>> decodeSpeciesRoutes(YamlNode.@Nullable Mapping node) {
        if (node == null || node.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<EntityType, WeightedPool>> out = new LinkedHashMap<>(node.entries().size());
        for (var entry : node.entries().entrySet()) {
            if (!(entry.getValue() instanceof YamlNode.Mapping speciesMap)) {
                continue;
            }
            EnumMap<EntityType, WeightedPool> routes = new EnumMap<>(EntityType.class);
            for (var sp : speciesMap.entries().entrySet()) {
                EntityType type = PetTemplateLoader.resolveEntityType(sp.getKey());
                WeightedPool pool = WeightedPool.parseNode(sp.getValue());
                if (type != null && !pool.isEmpty()) {
                    routes.put(type, pool);
                }
            }
            if (!routes.isEmpty()) {
                out.put(entry.getKey().trim().toLowerCase(Locale.ROOT), Collections.unmodifiableMap(routes));
            }
        }
        return out.isEmpty() ? Map.of() : Collections.unmodifiableMap(out);
    }
}
