package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.engine.item.Materials;
import com.aether.engine.particle.ParticleFx.ParticleSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockFxCodec.Fx;
import com.aether.sky.addon.oneblock.OneBlockRanges.SoundSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ParticleBurstSpec;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Configuration model and YAML codec for {@code spread.yml}, compiling vanilla and custom block
 * spreading rules with O(1) {@link EnumSet} target masks, same-chunk radius limits, and cached
 * {@link ParticleBurstSpec}/{@link SoundSpec}.
 */
final class OneBlockSpreadConfig {

    static final int MAX_SAME_CHUNK_RADIUS = 4;

    private static final Set<String> ROOT_KEYS = Set.of("enabled", "allow-bonemeal", "view-radius", "rules");
    private static final Set<String> RULE_KEYS = Set.of(
            "chance", "radius", "vertical-radius", "max-blocks", "require-air-above",
            "targets", "result", "decor-chance", "decor-blocks", "particle", "sound"
    );

    private record RawRule(
            double chance,
            int radius,
            int verticalRadius,
            int maxBlocks,
            boolean requireAirAbove,
            List<String> targets,
            String result,
            double decorChance,
            List<String> decorBlocks,
            Fx fx
    ) {}

    private record RawSpread(
            boolean enabled,
            boolean allowBonemeal,
            double viewRadius,
            Map<String, RawRule> rules
    ) {}

    /** Precompiled immutable spreading rule cached directly onto {@link OneBlockProgress.StageView}. */
    record SpreadRule(
            BlockEntry source,
            double chance,
            int radius,
            int verticalRadius,
            int maxBlocks,
            boolean requireAirAbove,
            Set<Material> targets,
            BlockEntry result,
            double decorChance,
            Material[] decorBlocks,
            @Nullable ParticleBurstSpec particle,
            @Nullable SoundSpec sound
    ) {
        SpreadRule {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(targets, "targets");
            Objects.requireNonNull(result, "result");
            decorBlocks = decorBlocks.clone();
            if (radius < 1 || radius > MAX_SAME_CHUNK_RADIUS || verticalRadius < 0 || verticalRadius > 2
                    || maxBlocks < 1
                    || chance < 0.0D || chance > 1.0D || decorChance < 0.0D || decorChance > 1.0D) {
                throw new IllegalArgumentException("Invalid spread rule for " + source);
            }
        }

        @Nullable ParticleSpec particleSpec() {
            return particle != null ? particle.spec() : null;
        }
    }

    /** Immutable spread configuration supporting both vanilla {@link EnumMap} and custom block ID lookups. */
    record SpreadConfig(
            boolean enabled,
            boolean allowBonemeal,
            double viewRadius,
            Map<Material, SpreadRule> vanillaRules,
            Map<String, SpreadRule> customRules, SourceSpan source
    ) {
        static final SpreadConfig DISABLED = new SpreadConfig(false, false, 28.0D, Map.of(), Map.of(), SourceSpan.UNKNOWN);

        SpreadConfig {
            Objects.requireNonNull(vanillaRules, "vanillaRules");
            Objects.requireNonNull(customRules, "customRules");
        }

        int ruleCount() {
            return vanillaRules.size() + customRules.size();
        }

        @Nullable SpreadRule ruleFor(Material source) {
            return enabled ? vanillaRules.get(source) : null;
        }

        @Nullable SpreadRule ruleFor(BlockEntry entry) {
            if (!enabled) return null;
            return entry.isCustom() ? customRules.get(entry.customBlockId()) : vanillaRules.get(entry.vanillaMaterial());
        }
    }

    private static final YamlCodec<Double> UNIT_PROB = YamlCodec.doubleRange(0.0D, 1.0D);
    private static final YamlCodec<Integer> RADIUS_CODEC = YamlCodec.intRange(1, MAX_SAME_CHUNK_RADIUS);
    private static final YamlCodec<Integer> VERT_RADIUS_CODEC = YamlCodec.intRange(0, 2);
    private static final YamlCodec<Integer> MAX_BLOCKS_CODEC = YamlCodec.intRange(1, 8);
    private static final YamlCodec<List<String>> STRING_LIST = YamlCodec.listOf(YamlCodec.NON_BLANK_STRING);
    private static final YamlCodec<RawRule> RAW_RULE_CODEC = OneBlockSpreadConfig::decodeRawRule;

    static final YamlCodec<SpreadConfig> CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("enabled", true),
            YamlCodec.BOOL.optional("allow-bonemeal", true),
            YamlCodec.doubleRange(4.0D, 64.0D).optional("view-radius", 28.0D),
            YamlCodec.mapOf(RAW_RULE_CODEC).optional("rules", Map.of()),
            RawSpread::new
    ).flatMap(OneBlockSpreadConfig::compile);

    private OneBlockSpreadConfig() {}

    /** Merges enabled pack {@code spread.yml} configs deterministically, rejecting duplicate rule sources. */
    static SpreadConfig merge(List<SpreadConfig> parts, ConfigDiagnostics diag) {
        if (parts.isEmpty()) return SpreadConfig.DISABLED;
        if (parts.size() == 1) return parts.getFirst();
        boolean enabled = false;
        boolean allowBonemeal = false;
        double viewRadius = 0;
        EnumMap<Material, SpreadRule> vanilla = new EnumMap<>(Material.class);
        Map<String, SpreadRule> custom = new HashMap<>();
        for (SpreadConfig part : parts) {
            if (!part.enabled()) continue;
            enabled = true;
            allowBonemeal |= part.allowBonemeal();
            viewRadius = Math.max(viewRadius, part.viewRadius());
            for (var e : part.vanillaRules().entrySet()) {
                if (vanilla.putIfAbsent(e.getKey(), e.getValue()) != null) {
                    diag.error(part.source(), "spread.rules." + e.getKey(), "Duplicate spread rule for " + e.getKey());
                }
            }
            for (var e : part.customRules().entrySet()) {
                if (custom.putIfAbsent(e.getKey(), e.getValue()) != null) {
                    diag.error(part.source(), "spread.rules." + e.getKey(), "Duplicate spread rule for " + e.getKey());
                }
            }
        }
        return enabled ? new SpreadConfig(true, allowBonemeal, viewRadius,
                Collections.unmodifiableMap(vanilla), Collections.unmodifiableMap(custom), parts.getFirst().source()) : SpreadConfig.DISABLED;
    }

    private static @Nullable RawRule decodeRawRule(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Spread rule must be a YAML mapping");
            return null;
        }
        int errBefore = diag.errors().size();
        OneBlockFxCodec.rejectUnknownKeys(mapping, RULE_KEYS, diag);
        YamlFieldReader r = mapping.reader(diag);
        double chance = r.opt("chance", UNIT_PROB, 0.18D);
        int radius = r.opt("radius", RADIUS_CODEC, 2);
        int vRadius = r.opt("vertical-radius", VERT_RADIUS_CODEC, 1);
        int maxBlocks = r.opt("max-blocks", MAX_BLOCKS_CODEC, 2);
        boolean airAbove = r.opt("require-air-above", YamlCodec.BOOL, true);
        List<String> targets = r.req("targets", STRING_LIST);
        String result = r.req("result", YamlCodec.NON_BLANK_STRING);
        double decorChance = r.opt("decor-chance", UNIT_PROB, 0.0D);
        List<String> decor = r.opt("decor-blocks", STRING_LIST, List.of());
        Fx fx = OneBlockFxCodec.parseFx(mapping, diag, 28.0D, 6, 0.35F, 0.04F, 0.85F, 1.05F);
        if (diag.errors().size() > errBefore || targets == null || result == null) return null;
        return new RawRule(chance, radius, vRadius, maxBlocks, airAbove, targets, result,
                decorChance, decor, fx);
    }

    private static @Nullable SpreadConfig compile(RawSpread raw, YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Mapping mapping) OneBlockFxCodec.rejectUnknownKeys(mapping, ROOT_KEYS, diag);
        if (diag.hasErrors()) return null;
        EnumMap<Material, SpreadRule> vanilla = new EnumMap<>(Material.class);
        Map<String, SpreadRule> custom = new HashMap<>();
        for (var entry : raw.rules.entrySet()) {
            BlockEntry source = OneBlockConfig.parseBlockEntry(entry.getKey(), Map.of());
            if (source == null) {
                diag.error(node.span(), node.path(), "Spread source must be a full-cube solid or custom block: " + entry.getKey());
                return null;
            }
            SpreadRule rule = compileRule(source, entry.getValue(), raw.viewRadius, node, diag);
            if (rule == null) return null;
            var prior = source.isCustom() ? custom.putIfAbsent(source.customBlockId(), rule)
                    : vanilla.putIfAbsent(source.vanillaMaterial(), rule);
            if (prior != null) diag.error(node.span(), node.path(), "重复扩散源 " + entry.getKey());
        }
        return new SpreadConfig(raw.enabled, raw.allowBonemeal, raw.viewRadius,
                Collections.unmodifiableMap(vanilla), Collections.unmodifiableMap(custom), node.span());
    }

    private static @Nullable SpreadRule compileRule(
            BlockEntry source, RawRule raw, double viewRadius, YamlNode node, ConfigDiagnostics diag
    ) {
        BlockEntry result = OneBlockConfig.parseBlockEntry(raw.result, Map.of());
        if (result == null) {
            diag.error(node.span(), node.path(), "Spread result must be a full-cube solid or custom block: " + raw.result);
            return null;
        }
        EnumSet<Material> targets = parseTargets(raw.targets, node, diag);
        if (targets == null) return null;
        Material[] decor = parseDecor(raw.decorBlocks, node, diag);
        if (decor == null) return null;
        ParticleBurstSpec burst = raw.fx.particle() != null
                ? new ParticleBurstSpec(
                        new ParticleSpec(raw.fx.particle().spec().particle(), raw.fx.particle().spec().data(), viewRadius),
                        raw.fx.particle().style(), raw.fx.particle().deferredMaterial())
                : null;
        return new SpreadRule(
                source, raw.chance, raw.radius, raw.verticalRadius, raw.maxBlocks, raw.requireAirAbove,
                Collections.unmodifiableSet(targets), result, raw.decorChance, decor, burst, raw.fx.sound()
        );
    }

    private static @Nullable EnumSet<Material> parseTargets(
            List<String> tokens, YamlNode node, ConfigDiagnostics diag
    ) {
        if (tokens.isEmpty()) {
            diag.error(node.span(), node.path(), "Spread rule requires at least one target material");
            return null;
        }
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        for (String token : tokens) {
            Material mat = Materials.match(token);
            if (mat == null || Materials.isAir(mat) || org.bukkit.Bukkit.getServer() != null && !mat.isBlock()) {
                diag.error(node.span(), node.path(), "Unknown spread target material: " + token);
                return null;
            }
            set.add(mat);
        }
        return set;
    }

    private static Material @Nullable [] parseDecor(List<String> tokens, YamlNode node, ConfigDiagnostics diag) {
        Material[] arr = new Material[tokens.size()];
        for (int i = 0; i < tokens.size(); i++) {
            Material mat = Materials.match(tokens.get(i));
            if (mat == null || Materials.isAir(mat) || org.bukkit.Bukkit.getServer() != null && !mat.isBlock()) {
                diag.error(node.span(), node.path(), "Unknown spread decor material: " + tokens.get(i));
                return null;
            }
            arr[i] = mat;
        }
        return arr;
    }
}
