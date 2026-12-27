package com.aether.sky.app.policy;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;
import com.aether.sky.app.policy.PermissionPolicyConfig.ExposureMode;
import com.aether.sky.app.policy.PermissionPolicyConfig.ExposureSpec;
import com.aether.sky.app.policy.PermissionPolicyConfig.InitialTemplateSpec;
import com.aether.sky.app.policy.PermissionPolicyConfig.PresetSpec;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.app.policy.PermissionPolicyConfig.WorldPolicySpec;
import com.aether.sky.domain.TriStateBitSet.Value;
import com.aether.sky.domain.TriStateBitSet;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/** Immutable bitset-compiled policy snapshot for the global baseline or one managed world. */
@ThreadSafe
public final class CompiledWorldPolicy {

    /** Compiled initial template permissions with priority. */
    public record CompiledTemplateInit(String id, int priority, TriStateBitSet bits) {
        public CompiledTemplateInit {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(bits, "bits");
        }
    }

    /** Compiled visitor security preset ready for O(1) application and menu rendering. */
    public record CompiledPreset(
            String id,
            Material icon,
            boolean locked,
            TriStateBitSet visitors,
            Map<String, String> labels,
            Map<String, String> descriptions
    ) {
        public CompiledPreset {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(icon, "icon");
            Objects.requireNonNull(visitors, "visitors");
            labels = Map.copyOf(Objects.requireNonNull(labels, "labels"));
            descriptions = Map.copyOf(Objects.requireNonNull(descriptions, "descriptions"));
        }
    }

    /** Compiled initial-state templates and visitor presets for one world. */
    public record Seed(
            Map<String, CompiledTemplateInit> initialTemplates,
            TriStateBitSet initialRules,
            String defaultPreset,
            Map<String, CompiledPreset> presets
    ) {
        public Seed {
            initialTemplates = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(initialTemplates, "initialTemplates")));
            Objects.requireNonNull(initialRules, "initialRules");
            Objects.requireNonNull(defaultPreset, "defaultPreset");
            presets = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(presets, "presets")));
        }
    }

    private final String worldKey;
    private final Map<String, String> displayNames;
    private final TriStateBitSet forced;
    private final TriStateBitSet defaults;
    private final Map<String, ExposureSpec> exposure;
    private final Seed seed;
    private final boolean defaultLocked;

    private CompiledWorldPolicy(
            String worldKey,
            Map<String, String> displayNames,
            TriStateBitSet forced,
            TriStateBitSet defaults,
            Map<String, ExposureSpec> exposure,
            Seed seed,
            boolean defaultLocked
    ) {
        this.worldKey = worldKey;
        this.displayNames = displayNames;
        this.forced = forced;
        this.defaults = defaults;
        this.exposure = exposure;
        this.seed = seed;
        this.defaultLocked = defaultLocked;
    }

    /** Compiles a {@link WorldPolicySpec} against live registered permission IDs. */
    public static CompiledWorldPolicy compile(
            WorldPolicySpec spec,
            Predicate<String> hasFlag,
            ToIntFunction<String> flagId,
            Set<String> memberDefaultFlags
    ) {
        for (String key : spec.overrides().exposure().keySet()) {
            if (!hasFlag.test(key)) throw new IllegalArgumentException("Unknown permission in exposure: " + key);
        }
        TriStateBitSet forced = compileMap(spec.overrides().forced(), hasFlag, flagId);
        TriStateBitSet defaults = compileMap(spec.overrides().defaults(), hasFlag, flagId);
        Map<String, CompiledTemplateInit> templates = new LinkedHashMap<>();
        for (InitialTemplateSpec template : spec.seed().initialTemplates().values()) {
            TriStateBitSet bits = compileLists(template.allow(), template.deny(), hasFlag, flagId);
            for (var addon : template.addonFlags().entrySet()) {
                if (hasFlag.test(addon.getKey())) bits = bits.with(flagId.applyAsInt(addon.getKey()), addon.getValue());
            }
            if (template.memberDefaults()) {
                for (String extra : memberDefaultFlags) {
                    if (hasFlag.test(extra) && bits.value(flagId.applyAsInt(extra)) == Value.INHERIT) {
                        bits = bits.with(flagId.applyAsInt(extra), Value.ALLOW);
                    }
                }
            }
            templates.put(template.id(), new CompiledTemplateInit(template.id(), template.priority(), bits));
        }
        TriStateBitSet rules = compileLists(spec.seed().initialRules(), List.of(), hasFlag, flagId);
        Map<String, CompiledPreset> presets = new LinkedHashMap<>();
        for (PresetSpec preset : spec.seed().presets().values()) {
            TriStateBitSet visitors = compileLists(preset.allow(), preset.deny(), hasFlag, flagId);
            presets.put(preset.id(), new CompiledPreset(
                    preset.id(), preset.icon(), preset.locked(), visitors, preset.labels(), preset.descriptions()));
        }
        CompiledPreset defPreset = Objects.requireNonNull(presets.get(spec.seed().defaultPreset()), "Missing default preset");
        return new CompiledWorldPolicy(spec.id(), spec.displayNames(), forced, defaults, spec.overrides().exposure(),
                new Seed(templates, rules, spec.seed().defaultPreset(), presets), defPreset.locked());
    }

    public String worldKey() { return worldKey; }
    @HotPath @ZeroAlloc public TriStateBitSet forced() { return forced; }
    @HotPath @ZeroAlloc public TriStateBitSet defaults() { return defaults; }
    @HotPath @ZeroAlloc public boolean defaultLocked() { return defaultLocked; }
    public Seed seed() { return seed; }

    public ExposureSpec exposure(String key) {
        return exposure.getOrDefault(key, ExposureSpec.DEFAULT);
    }

    public Map<String, String> displayNames() { return displayNames; }

    public boolean isVisible(TargetScope scope, String key) {
        ExposureSpec spec = exposure(key);
        return spec.mode() != ExposureMode.HIDDEN && spec.allowsScope(scope);
    }

    public boolean isReadOnly(TargetScope scope, String key, int flagId) {
        if (forced.value(flagId) != Value.INHERIT) return true;
        ExposureSpec spec = exposure(key);
        return spec.mode() != ExposureMode.EDITABLE || !spec.allowsScope(scope);
    }

    public @Nullable CompiledPreset preset(String id) {
        return seed.presets().get(id.toLowerCase(Locale.ROOT));
    }

    private static TriStateBitSet compileMap(
            Map<String, Value> map, Predicate<String> hasFlag, ToIntFunction<String> flagId
    ) {
        TriStateBitSet bits = TriStateBitSet.EMPTY;
        for (var entry : map.entrySet()) {
            if (!hasFlag.test(entry.getKey())) {
                throw new IllegalArgumentException("Unknown permission in policy: " + entry.getKey());
            }
            bits = bits.with(flagId.applyAsInt(entry.getKey()), entry.getValue());
        }
        return bits;
    }

    private static TriStateBitSet compileLists(
            List<String> allow, List<String> deny, Predicate<String> hasFlag, ToIntFunction<String> flagId
    ) {
        TriStateBitSet bits = TriStateBitSet.EMPTY;
        for (String key : allow) {
            if (!hasFlag.test(key)) throw new IllegalArgumentException("Unknown permission in allow list: " + key);
            bits = bits.with(flagId.applyAsInt(key), Value.ALLOW);
        }
        for (String key : deny) {
            if (!hasFlag.test(key)) throw new IllegalArgumentException("Unknown permission in deny list: " + key);
            bits = bits.with(flagId.applyAsInt(key), Value.DENY);
        }
        return bits;
    }
}
