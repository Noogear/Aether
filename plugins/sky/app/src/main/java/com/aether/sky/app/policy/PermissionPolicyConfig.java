package com.aether.sky.app.policy;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlInheritance;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.sky.domain.RoleLadder;
import com.aether.sky.domain.TriStateBitSet.Value;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Reloadable server permission policy catalog covering custom flags, global rules, and per-world templates. */
public record PermissionPolicyConfig(
        Map<String, CustomFlagSpec> customFlags,
        WorldPolicySpec global,
        Map<String, WorldPolicySpec> worlds
) {
    /** Evaluation domain separating world-scoped spatial permissions from island-wide administrative permissions. */
    public enum FlagDomain { WORLD, ISLAND }

    /** Visibility and mutability of a permission flag inside player-facing commands and editors. */
    public enum ExposureMode { EDITABLE, READONLY, HIDDEN }

    /** Strongly typed editing target scope replacing string heuristics. */
    public enum TargetScope { ROLE, MEMBER, VISITOR, RULE }

    /** Server-defined permission flag declaration registered alongside built-in and addon flags. */
    public record CustomFlagSpec(
            String key,
            String parent,
            FlagDomain domain,
            boolean membersOnly,
            boolean memberDefault,
            Map<String, String> labels
    ) {
        public CustomFlagSpec {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(parent, "parent");
            Objects.requireNonNull(domain, "domain");
            labels = Map.copyOf(Objects.requireNonNull(labels, "labels"));
        }
    }

    /** Per-flag exposure rule controlling player visibility and editable scopes. */
    public record ExposureSpec(ExposureMode mode, Set<TargetScope> scopes) {
        public static final ExposureSpec DEFAULT = new ExposureSpec(ExposureMode.EDITABLE, Set.of());

        public ExposureSpec {
            Objects.requireNonNull(mode, "mode");
            scopes = scopes.isEmpty() ? Set.of() : Collections.unmodifiableSet(EnumSet.copyOf(scopes));
        }

        public boolean allowsScope(TargetScope scope) {
            return scopes.isEmpty() || scopes.contains(scope);
        }
    }

    /** Initial role priority and granted/denied flags seeded for newly created islands and worlds. */
    public record InitialRoleSpec(String id, int priority, List<String> allow, List<String> deny) {
        public InitialRoleSpec {
            Objects.requireNonNull(id, "id");
            if (RoleLadder.checkCustom(priority) != RoleLadder.Violation.NONE) {
                throw new IllegalArgumentException("Invalid role priority for " + id + ": " + priority);
            }
            allow = List.copyOf(Objects.requireNonNull(allow, "allow"));
            deny = List.copyOf(Objects.requireNonNull(deny, "deny"));
        }
    }

    /** Declarative visitor security preset rendered dynamically in the security menu. */
    public record PresetSpec(
            String id,
            Material icon,
            boolean locked,
            List<String> allow,
            List<String> deny,
            Map<String, String> labels,
            Map<String, String> descriptions
    ) {
        public PresetSpec {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(icon, "icon");
            allow = List.copyOf(Objects.requireNonNull(allow, "allow"));
            deny = List.copyOf(Objects.requireNonNull(deny, "deny"));
            labels = Map.copyOf(Objects.requireNonNull(labels, "labels"));
            descriptions = Map.copyOf(Objects.requireNonNull(descriptions, "descriptions"));
        }
    }

    /** Server forced overrides, fallback defaults, and player exposure rules for one policy scope. */
    public record Overrides(
            Map<String, Value> forced,
            Map<String, Value> defaults,
            Map<String, ExposureSpec> exposure
    ) {
        public static final Overrides EMPTY = new Overrides(Map.of(), Map.of(), Map.of());

        public Overrides {
            forced = Map.copyOf(Objects.requireNonNull(forced, "forced"));
            defaults = Map.copyOf(Objects.requireNonNull(defaults, "defaults"));
            exposure = Map.copyOf(Objects.requireNonNull(exposure, "exposure"));
        }
    }

    /** New-island role, environment rule, and visitor preset templates for one policy scope. */
    public record TemplateSeed(
            Map<String, InitialRoleSpec> initialRoles,
            List<String> initialRules,
            String defaultPreset,
            Map<String, PresetSpec> presets
    ) {
        public TemplateSeed {
            initialRoles = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(initialRoles, "initialRoles")));
            initialRules = List.copyOf(Objects.requireNonNull(initialRules, "initialRules"));
            Objects.requireNonNull(defaultPreset, "defaultPreset");
            presets = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(presets, "presets")));
        }
    }

    /** Resolved policy specification for the global baseline or a specific managed world. */
    public record WorldPolicySpec(
            String id,
            Map<String, String> displayNames,
            Overrides overrides,
            TemplateSeed seed
    ) {
        public WorldPolicySpec {
            Objects.requireNonNull(id, "id");
            displayNames = Map.copyOf(Objects.requireNonNull(displayNames, "displayNames"));
            Objects.requireNonNull(overrides, "overrides");
            Objects.requireNonNull(seed, "seed");
        }
    }

    private static final Pattern FLAG_KEY_PATTERN = Pattern.compile("[a-z0-9_:-]{1,128}");
    private static final Pattern WORLD_KEY_PATTERN = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final Pattern PRESET_ID_PATTERN = Pattern.compile("[a-z0-9_-]{1,32}");
    private static final YamlCodec<Value> EXPLICIT_VALUE = YamlCodec.enumOf(Value.class)
            .validate(v -> v != Value.INHERIT, "Expected ALLOW or DENY");
    private static final YamlCodec<Material> ITEM_MATERIAL = YamlCodec.NON_BLANK_STRING.flatMap((raw, node, diag) -> {
        Material mat = Material.matchMaterial(raw.strip());
        if (mat == null || (Bukkit.getServer() != null && !mat.isItem())) {
            diag.error(node.span(), node.path(), "Unknown item material: " + raw);
            return null;
        }
        return mat;
    });
    private static final YamlCodec<ExposureSpec> EXPOSURE_CODEC = YamlCodec.mapping("Expected exposure mapping", r -> {
        ExposureMode mode = r.opt("mode", YamlCodec.enumOf(ExposureMode.class), ExposureMode.EDITABLE);
        List<TargetScope> rawScopes = r.opt("scopes", YamlCodec.listOf(YamlCodec.enumOf(TargetScope.class)), List.of());
        if (r.hasErrors()) return null;
        Set<TargetScope> scopes = rawScopes.isEmpty() ? Set.of() : EnumSet.copyOf(rawScopes);
        return new ExposureSpec(mode, scopes);
    });

    public PermissionPolicyConfig {
        customFlags = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(customFlags, "customFlags")));
        Objects.requireNonNull(global, "global");
        worlds = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(worlds, "worlds")));
    }

    /** Creates the built-in default policy matching standard Sky roles, rules, and visitor presets. */
    public static PermissionPolicyConfig defaults() {
        Map<String, InitialRoleSpec> roles = new LinkedHashMap<>();
        roles.put("coop", new InitialRoleSpec("coop", 10,
                List.of("build", "interact", "entities", "items", "travel"),
                List.of("spawner", "beacon", "hopper", "sethome", "fly")));
        roles.put("member", new InitialRoleSpec("member", 100,
                List.of("build", "interact", "entities", "items", "travel", "sethome"),
                List.of("spawner", "beacon", "hopper")));
        roles.put("manager", new InitialRoleSpec("manager", 500,
                List.of("build", "interact", "entities", "items", "travel", "sethome", "team", "settings"),
                List.of("spawner", "beacon", "hopper")));
        Map<String, PresetSpec> presets = defaultPresets();
        TemplateSeed seed = new TemplateSeed(roles,
                List.of("pistons", "fluid", "spawn", "visitor_safe", "visitor_keep"), "private", presets);
        return new PermissionPolicyConfig(Map.of(), new WorldPolicySpec("global", Map.of(), Overrides.EMPTY, seed), Map.of());
    }

    private static Map<String, PresetSpec> defaultPresets() {
        Map<String, PresetSpec> presets = new LinkedHashMap<>();
        presets.put("private", new PresetSpec("private", Material.IRON_DOOR, true, List.of(), List.of(), Map.of(), Map.of()));
        presets.put("tour", new PresetSpec("tour", Material.OAK_DOOR, false, List.of("door", "button"), List.of(), Map.of(), Map.of()));
        presets.put("market", new PresetSpec("market", Material.EMERALD, false,
                List.of("door", "button", "trade", "sign"), List.of(), Map.of(), Map.of()));
        presets.put("friends", new PresetSpec("friends", Material.BRICKS, false,
                List.of("place", "break", "door", "button", "items", "custom", "furniture"), List.of(), Map.of(), Map.of()));
        return presets;
    }

    /** Parses and resolves template inheritance for a {@code permissions.yml} root section. */
    public static @Nullable PermissionPolicyConfig parse(YamlSection root, ConfigDiagnostics diag) {
        PermissionPolicyConfig base = defaults();
        Map<String, CustomFlagSpec> customFlags = parseCustomFlags(root.section("custom-flags"), diag);
        Map<String, YamlSection> inheritable = new LinkedHashMap<>();
        YamlSection globalSec = root.section("global");
        inheritable.put("global", globalSec);
        YamlSection worldsSec = root.section("worlds");
        for (String key : worldsSec.keys()) {
            if ("global".equals(key)) {
                diag.error(worldsSec, key, "World template cannot be named 'global'");
                continue;
            }
            if (!WORLD_KEY_PATTERN.matcher(key).matches()) {
                diag.error(worldsSec, key, "Invalid world policy key (expected [a-z0-9_-]{1,64}): " + key);
                continue;
            }
            inheritable.put(key, worldsSec.section(key));
        }
        Map<String, YamlSection> resolved = YamlInheritance.resolve(inheritable, diag);
        if (diag.hasErrors()) return null;
        WorldPolicySpec global = decodeWorld("global", resolved.getOrDefault("global", globalSec), base.global(), diag);
        if (global == null) return null;
        Map<String, WorldPolicySpec> worlds = new LinkedHashMap<>();
        for (var entry : resolved.entrySet()) {
            if ("global".equals(entry.getKey())) continue;
            WorldPolicySpec spec = decodeWorld(entry.getKey(), entry.getValue(), global, diag);
            if (spec != null) worlds.put(entry.getKey(), spec);
        }
        return diag.hasErrors() ? null : new PermissionPolicyConfig(customFlags, global, worlds);
    }

    private static Map<String, CustomFlagSpec> parseCustomFlags(YamlSection section, ConfigDiagnostics diag) {
        Map<String, CustomFlagSpec> out = new LinkedHashMap<>();
        for (String key : section.keys()) {
            if (!FLAG_KEY_PATTERN.matcher(key).matches()) {
                diag.error(section, key, "Invalid custom permission key: " + key);
                continue;
            }
            YamlSection entry = section.section(key);
            CustomFlagSpec decoded = customFlagCodec(key).decode(entry.asNode(), diag);
            if (decoded != null) out.put(key, decoded);
        }
        return out;
    }

    private static YamlCodec<CustomFlagSpec> customFlagCodec(String key) {
        return YamlCodec.mapping("Expected custom flag mapping", r -> {
            String parent = r.opt("parent", YamlCodec.STRING, "").strip();
            FlagDomain domain = r.opt("domain", YamlCodec.enumOf(FlagDomain.class), FlagDomain.WORLD);
            boolean membersOnly = r.opt("members-only", YamlCodec.BOOL, false);
            boolean memberDefault = r.opt("member-default", YamlCodec.BOOL, false);
            Map<String, String> labels = r.opt("labels", YamlCodec.mapOf(YamlCodec.STRING), Map.of());
            return new CustomFlagSpec(key, parent, domain, membersOnly, memberDefault, labels);
        });
    }

    private static @Nullable WorldPolicySpec decodeWorld(
            String id, YamlSection section, WorldPolicySpec fallback, ConfigDiagnostics diag
    ) {
        return worldCodec(id, fallback).decode(section.asNode(), diag);
    }

    private static YamlCodec<WorldPolicySpec> worldCodec(String id, WorldPolicySpec fallback) {
        return YamlCodec.mapping("Expected world policy mapping", r -> {
            Map<String, String> names = r.opt("display-name", YamlCodec.mapOf(YamlCodec.STRING), Map.of());
            Map<String, Value> forced = overlay(fallback.overrides().forced(),
                    r.opt("forced", YamlCodec.mapOf(EXPLICIT_VALUE), Map.of()));
            Map<String, Value> defs = overlay(fallback.overrides().defaults(),
                    r.opt("defaults", YamlCodec.mapOf(EXPLICIT_VALUE), Map.of()));
            Map<String, ExposureSpec> exposure = overlay(fallback.overrides().exposure(),
                    r.opt("exposure", YamlCodec.mapOf(EXPOSURE_CODEC), Map.of()));
            Map<String, InitialRoleSpec> roles = decodeRoles(
                    r.optMapping("initial-roles"), fallback.seed().initialRoles(), r.diagnostics());
            List<String> rules = r.opt("initial-rules", YamlCodec.STRING_LIST, fallback.seed().initialRules());
            Map<String, PresetSpec> presets = decodePresets(
                    r.optMapping("presets"), fallback.seed().presets(), r.diagnostics());
            String defaultPreset = r.opt("default-preset", YamlCodec.NON_BLANK_STRING, fallback.seed().defaultPreset())
                    .toLowerCase(Locale.ROOT);
            if (r.hasErrors()) return null;
            return validateWorldSpec(id, r, names, new Overrides(forced, defs, exposure), roles, rules, presets, defaultPreset);
        });
    }

    private static @Nullable WorldPolicySpec validateWorldSpec(
            String id, com.aether.core.config.YamlFieldReader r, Map<String, String> names, Overrides overrides,
            Map<String, InitialRoleSpec> roles, List<String> rules, Map<String, PresetSpec> presets, String defaultPreset
    ) {
        if (!presets.containsKey(defaultPreset)) {
            r.diagnostics().error(r.mapping().span(), r.mapping().path() + ".default-preset",
                    "Unknown default preset '" + defaultPreset + "' in policy '" + id + "'");
            return null;
        }
        for (String required : List.of("coop", "member", "manager")) {
            if (!roles.containsKey(required)) {
                r.diagnostics().error(r.mapping().span(), r.mapping().path() + ".initial-roles",
                        "Missing built-in initial role '" + required + "' in policy '" + id + "'");
                return null;
            }
        }
        return new WorldPolicySpec(id, names, overrides, new TemplateSeed(roles, rules, defaultPreset, presets));
    }

    private static <V> Map<String, V> overlay(Map<String, V> base, Map<String, V> extra) {
        if (base.isEmpty()) return extra;
        if (extra.isEmpty()) return base;
        Map<String, V> merged = new LinkedHashMap<>(base.size() + extra.size());
        merged.putAll(base);
        merged.putAll(extra);
        return merged;
    }

    private static Map<String, InitialRoleSpec> decodeRoles(
            YamlNode.@Nullable Mapping map, Map<String, InitialRoleSpec> fallback, ConfigDiagnostics diag
    ) {
        if (map == null || map.isEmpty()) return fallback;
        Map<String, InitialRoleSpec> out = new LinkedHashMap<>();
        for (var entry : map.entries().entrySet()) {
            String roleId = entry.getKey();
            InitialRoleSpec spec = roleCodec(roleId).decode(entry.getValue(), diag);
            if (spec != null) out.put(roleId, spec);
        }
        return out;
    }

    private static YamlCodec<InitialRoleSpec> roleCodec(String roleId) {
        return YamlCodec.mapping("Expected initial role mapping", r -> {
            Integer priority = r.req("priority", YamlCodec.intRange(1, RoleLadder.OWNER - 1));
            List<String> allow = r.opt("allow", YamlCodec.STRING_LIST, List.of());
            List<String> deny = r.opt("deny", YamlCodec.STRING_LIST, List.of());
            return priority == null ? null : new InitialRoleSpec(roleId, priority, allow, deny);
        });
    }

    private static Map<String, PresetSpec> decodePresets(
            YamlNode.@Nullable Mapping map, Map<String, PresetSpec> fallback, ConfigDiagnostics diag
    ) {
        if (map == null || map.isEmpty()) return fallback;
        Map<String, PresetSpec> out = new LinkedHashMap<>();
        for (var entry : map.entries().entrySet()) {
            String presetId = entry.getKey().toLowerCase(Locale.ROOT);
            if (!PRESET_ID_PATTERN.matcher(presetId).matches()) {
                diag.error(entry.getValue().span(), entry.getValue().path(),
                        "Invalid preset id (expected [a-z0-9_-]{1,32}): " + presetId);
                continue;
            }
            PresetSpec spec = presetCodec(presetId).decode(entry.getValue(), diag);
            if (spec != null) out.put(presetId, spec);
        }
        return out;
    }

    private static YamlCodec<PresetSpec> presetCodec(String presetId) {
        return YamlCodec.mapping("Expected preset mapping", r -> {
            Material icon = r.opt("icon", ITEM_MATERIAL, Material.OAK_DOOR);
            boolean locked = r.opt("locked", YamlCodec.BOOL, false);
            List<String> allow = r.opt("allow", YamlCodec.STRING_LIST, List.of());
            List<String> deny = r.opt("deny", YamlCodec.STRING_LIST, List.of());
            Map<String, String> labels = r.opt("labels", YamlCodec.mapOf(YamlCodec.STRING), Map.of());
            Map<String, String> descriptions = r.opt("descriptions", YamlCodec.mapOf(YamlCodec.STRING), Map.of());
            return new PresetSpec(presetId, icon, locked, allow, deny, labels, descriptions);
        });
    }
}
