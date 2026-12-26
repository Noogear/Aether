package com.aether.sky.app.policy;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.sky.app.policy.ActionTargetClassifier.CustomMatcher;
import com.aether.sky.app.policy.ActionTargetClassifier.CustomTables;
import com.aether.sky.app.policy.ActionTargetClassifier.EntityTables;
import com.aether.sky.app.policy.ActionTargetClassifier.MaterialTables;
import com.aether.sky.app.policy.ActionTargetClassifier.PrefixRule;
import com.aether.sky.app.policy.ProtectionRuleConfig.ActionSlot;
import com.aether.sky.app.policy.ProtectionRuleConfig.Defaults;
import com.aether.sky.app.policy.ProtectionRuleConfig.FlagPair;
import com.aether.sky.app.policy.ProtectionRuleConfig.TargetRule;
import com.aether.sky.app.policy.ProtectionRuleConfig.VanillaDefaults;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/** Compiles declarative {@link ProtectionRuleConfig} rules into O(1) classifier lookup tables. */
final class ActionTargetCompiler {

    private ActionTargetCompiler() {}

    static ActionTargetClassifier compile(ProtectionRuleConfig config, @Nullable ConfigDiagnostics diag) {
        Objects.requireNonNull(config, "config");
        Defaults defs = config.defaults();
        VanillaDefaults vd = defs.vanilla();
        Material[] allMaterials = Material.values();
        int matCount = allMaterials.length;

        FlagPair[] breakTable = filled(matCount, vd.breakBlock());
        FlagPair[] placeTable = filled(matCount, vd.placeBlock());
        @Nullable FlagPair[] interactTable = new FlagPair[matCount];
        FlagPair[] physicalTable = filled(matCount, vd.physical());
        @Nullable String[] physicalRuleTable = new String[matCount];
        @Nullable FlagPair[] useItemTable = new FlagPair[matCount];
        @Nullable FlagPair[] containerBlockTable = new FlagPair[matCount];

        CustomMatcher breakCustom = compileMaterialSlot(ActionSlot.BREAK, config.rulesFor(ActionSlot.BREAK), allMaterials, true, breakTable, null, diag);
        CustomMatcher placeCustom = compileMaterialSlot(ActionSlot.PLACE, config.rulesFor(ActionSlot.PLACE), allMaterials, true, placeTable, null, diag);
        CustomMatcher interactCustom = compileMaterialSlot(ActionSlot.INTERACT_BLOCK, config.rulesFor(ActionSlot.INTERACT_BLOCK), allMaterials, true, interactTable, null, diag);
        CustomMatcher physicalCustom = compileMaterialSlot(ActionSlot.PHYSICAL, config.rulesFor(ActionSlot.PHYSICAL), allMaterials, true, physicalTable, physicalRuleTable, diag);
        CustomMatcher useItemCustom = compileMaterialSlot(ActionSlot.USE_ITEM, config.rulesFor(ActionSlot.USE_ITEM), allMaterials, false, useItemTable, null, diag);

        EntityTables entityTables = compileEntities(config, vd, allMaterials, containerBlockTable, diag);
        return new ActionTargetClassifier(
                defs,
                new MaterialTables(breakTable, placeTable, interactTable, physicalTable, physicalRuleTable, useItemTable, containerBlockTable),
                entityTables,
                new CustomTables(breakCustom, placeCustom, interactCustom, physicalCustom, useItemCustom));
    }

    static void validatePermissions(ProtectionRuleConfig config, Predicate<String> knownFlag) {
        Defaults defs = config.defaults();
        checkPair(defs.vanilla().breakBlock(), knownFlag);
        checkPair(defs.vanilla().placeBlock(), knownFlag);
        checkPair(defs.vanilla().interactBlock(), knownFlag);
        checkPair(defs.vanilla().physical(), knownFlag);
        checkPair(defs.vanilla().interactEntity(), knownFlag);
        checkPair(defs.vanilla().damageEntity(), knownFlag);
        checkPair(defs.vanilla().openContainer(), knownFlag);
        checkPair(defs.custom().customBlockPlace(), knownFlag);
        checkPair(defs.custom().customBlockBreak(), knownFlag);
        checkPair(defs.custom().customBlockInteract(), knownFlag);
        checkPair(defs.custom().furniturePlace(), knownFlag);
        checkPair(defs.custom().furnitureBreak(), knownFlag);
        checkPair(defs.custom().furnitureInteract(), knownFlag);
        for (ActionSlot slot : ActionSlot.values()) {
            for (TargetRule rule : config.rulesFor(slot)) {
                checkPair(rule.permission(), knownFlag);
                if (rule.rule() != null && !knownFlag.test(rule.rule())) {
                    throw new IllegalArgumentException("Unknown rule key in protection config: " + rule.rule());
                }
            }
        }
    }

    private static void checkPair(FlagPair pair, Predicate<String> knownFlag) {
        if (!knownFlag.test(pair.primary())) {
            throw new IllegalArgumentException("Unknown permission in protection config: " + pair.primary());
        }
        if (pair.secondary() != null && !knownFlag.test(pair.secondary())) {
            throw new IllegalArgumentException("Unknown secondary permission in protection config: " + pair.secondary());
        }
    }

    private static FlagPair[] filled(int len, FlagPair fallback) {
        FlagPair[] arr = new FlagPair[len];
        Arrays.fill(arr, fallback);
        return arr;
    }

    private static CustomMatcher compileMaterialSlot(
            ActionSlot slot, List<TargetRule> rules, Material[] all, boolean blockOnly,
            @Nullable FlagPair[] table, @Nullable String @Nullable [] ruleTable, @Nullable ConfigDiagnostics diag
    ) {
        if (rules.isEmpty()) return CustomMatcher.EMPTY;
        boolean[] claimed = new boolean[all.length];
        Map<String, FlagPair> exact = new HashMap<>();
        List<PrefixRule> prefixes = new ArrayList<>();
        for (TargetRule rule : rules) {
            for (String raw : rule.targets()) {
                compileMaterialToken(slot, raw.strip(), all, blockOnly, rule, table, ruleTable, claimed, exact, prefixes, diag);
            }
        }
        return exact.isEmpty() && prefixes.isEmpty()
                ? CustomMatcher.EMPTY
                : new CustomMatcher(Map.copyOf(exact), prefixes.toArray(PrefixRule[]::new));
    }

    private static void compileMaterialToken(
            ActionSlot slot, String token, Material[] all, boolean blockOnly, TargetRule rule,
            @Nullable FlagPair[] table, @Nullable String @Nullable [] ruleTable, boolean[] claimed,
            Map<String, FlagPair> exact, List<PrefixRule> prefixes, @Nullable ConfigDiagnostics diag
    ) {
        if (token.isEmpty()) return;
        String lower = token.toLowerCase(Locale.ROOT);
        if (blockOnly && (lower.startsWith("block:") || lower.startsWith("furniture:"))) {
            int colon = lower.indexOf(':');
            recordCustom(slot, lower.substring(colon + 1), rule.permission(), exact, prefixes, diag);
        } else if (!blockOnly && lower.startsWith("item:")) {
            recordCustom(slot, lower.substring("item:".length()), rule.permission(), exact, prefixes, diag);
        } else if (lower.startsWith("block:") || lower.startsWith("item:") || lower.startsWith("furniture:")) {
            report(diag, slot, "Incompatible custom target prefix '" + token + "' in slot '" + slot.yamlKey() + "'");
        } else if (lower.startsWith("#")) {
            applyTag(slot, lower.substring(1), blockOnly, rule, table, ruleTable, claimed, diag);
        } else if (token.indexOf('*') >= 0) {
            applyWildcard(slot, token.toUpperCase(Locale.ROOT), all, blockOnly, rule, table, ruleTable, claimed, diag);
        } else {
            applyExactMaterial(slot, token, blockOnly, rule, table, ruleTable, claimed, diag);
        }
    }

    private static void recordCustom(
            ActionSlot slot, String id, FlagPair permission, Map<String, FlagPair> exact,
            List<PrefixRule> prefixes, @Nullable ConfigDiagnostics diag
    ) {
        if (id.isEmpty()) {
            report(diag, slot, "Blank custom target ID in slot '" + slot.yamlKey() + "'");
            return;
        }
        int star = id.indexOf('*');
        if (star >= 0) {
            if (star != id.length() - 1) {
                report(diag, slot, "Custom target wildcard '*' is only supported as a suffix: " + id);
                return;
            }
            prefixes.add(new PrefixRule(id.substring(0, star), permission));
        } else {
            exact.putIfAbsent(id, permission);
        }
    }

    private static void applyTag(
            ActionSlot slot, String rawKey, boolean blockOnly, TargetRule rule,
            @Nullable FlagPair[] table, @Nullable String @Nullable [] ruleTable, boolean[] claimed,
            @Nullable ConfigDiagnostics diag
    ) {
        NamespacedKey key = NamespacedKey.fromString(rawKey);
        if (key == null) {
            report(diag, slot, "Invalid tag key '#" + rawKey + "'");
            return;
        }
        if (Bukkit.getServer() == null) return;
        String registry = blockOnly ? Tag.REGISTRY_BLOCKS : Tag.REGISTRY_ITEMS;
        Tag<Material> tag = Bukkit.getTag(registry, key, Material.class);
        if (tag == null) {
            report(diag, slot, "Unknown " + registry + " tag '#" + rawKey + "'");
            return;
        }
        for (Material m : tag.getValues()) claimMaterial(m, rule, table, ruleTable, claimed);
    }

    private static void applyWildcard(
            ActionSlot slot, String pattern, Material[] all, boolean blockOnly, TargetRule rule,
            @Nullable FlagPair[] table, @Nullable String @Nullable [] ruleTable, boolean[] claimed,
            @Nullable ConfigDiagnostics diag
    ) {
        boolean matched = false;
        for (Material m : all) {
            if (!matchesSlotKind(m, blockOnly)) continue;
            if (matchesGlob(m.name(), pattern)) {
                claimMaterial(m, rule, table, ruleTable, claimed);
                matched = true;
            }
        }
        if (!matched) report(diag, slot, "Wildcard target '" + pattern + "' matched no materials");
    }

    private static void applyExactMaterial(
            ActionSlot slot, String token, boolean blockOnly, TargetRule rule,
            @Nullable FlagPair[] table, @Nullable String @Nullable [] ruleTable, boolean[] claimed,
            @Nullable ConfigDiagnostics diag
    ) {
        Material m = Material.matchMaterial(token);
        if (m == null || (blockOnly && !matchesSlotKind(m, true))) {
            report(diag, slot, "Unknown material target '" + token + "' in slot '" + slot.yamlKey() + "'");
            return;
        }
        claimMaterial(m, rule, table, ruleTable, claimed);
    }

    private static boolean matchesSlotKind(Material m, boolean blockOnly) {
        if (m.name().startsWith("LEGACY_")) return false;
        if (Bukkit.getServer() == null) return true;
        return blockOnly ? m.isBlock() : m.isItem();
    }

    private static void claimMaterial(
            Material m, TargetRule rule, @Nullable FlagPair[] table,
            @Nullable String @Nullable [] ruleTable, boolean[] claimed
    ) {
        int ord = m.ordinal();
        if (claimed[ord]) return;
        claimed[ord] = true;
        table[ord] = rule.permission();
        if (ruleTable != null) ruleTable[ord] = rule.rule();
    }

    /** Matches arbitrary {@code *} wildcards in linear time without regex allocation. */
    static boolean matchesGlob(String value, String pattern) {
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

    private static EntityTables compileEntities(
            ProtectionRuleConfig config, VanillaDefaults vd, Material[] allMaterials,
            @Nullable FlagPair[] containerBlocks, @Nullable ConfigDiagnostics diag
    ) {
        EntityType[] allEntities = EntityType.values();
        Map<String, EntityType> entityIndex = new HashMap<>(allEntities.length * 2);
        for (EntityType type : allEntities) entityIndex.put(type.name(), type);
        @Nullable FlagPair[] interact = new FlagPair[allEntities.length];
        @Nullable FlagPair[] damage = new FlagPair[allEntities.length];
        @Nullable FlagPair[] containerEntities = new FlagPair[allEntities.length];
        @Nullable FlagPair[] interactArchetypes = compileInteractEntities(
                config.rulesFor(ActionSlot.INTERACT_ENTITY), entityIndex, interact, diag);
        FlagPair hangingDamage = compileDamageEntities(config.rulesFor(ActionSlot.DAMAGE_ENTITY), entityIndex, damage, diag);
        FlagPair villagerContainer = compileOpenContainers(
                config.rulesFor(ActionSlot.OPEN_CONTAINER), vd.openContainer(), entityIndex, containerEntities,
                allMaterials, containerBlocks, diag);
        return new EntityTables(interact, damage, containerEntities,
                interactArchetypes[0], interactArchetypes[1], hangingDamage, villagerContainer);
    }

    private static @Nullable FlagPair[] compileInteractEntities(
            List<TargetRule> rules, Map<String, EntityType> entityIndex,
            @Nullable FlagPair[] interact, @Nullable ConfigDiagnostics diag
    ) {
        @Nullable FlagPair[] archetypes = new FlagPair[2];
        for (TargetRule rule : rules) {
            for (String target : rule.targets()) {
                String lower = target.strip().toLowerCase(Locale.ROOT);
                if ("@villager".equals(lower)) {
                    if (archetypes[0] == null) archetypes[0] = rule.permission();
                } else if ("@vehicle".equals(lower)) {
                    if (archetypes[1] == null) archetypes[1] = rule.permission();
                } else {
                    claimEntity(ActionSlot.INTERACT_ENTITY, target, rule.permission(), entityIndex, interact, diag);
                }
            }
        }
        return archetypes;
    }

    private static @Nullable FlagPair compileDamageEntities(
            List<TargetRule> rules, Map<String, EntityType> entityIndex,
            @Nullable FlagPair[] damage, @Nullable ConfigDiagnostics diag
    ) {
        FlagPair hanging = null;
        for (TargetRule rule : rules) {
            for (String target : rule.targets()) {
                if ("@hanging".equalsIgnoreCase(target.strip())) {
                    if (hanging == null) hanging = rule.permission();
                } else {
                    claimEntity(ActionSlot.DAMAGE_ENTITY, target, rule.permission(), entityIndex, damage, diag);
                }
            }
        }
        return hanging;
    }

    private static FlagPair compileOpenContainers(
            List<TargetRule> rules, FlagPair fallback, Map<String, EntityType> entityIndex,
            @Nullable FlagPair[] containerEntities, Material[] allMaterials,
            @Nullable FlagPair[] containerBlocks, @Nullable ConfigDiagnostics diag
    ) {
        FlagPair villager = fallback;
        boolean villagerSet = false;
        boolean[] claimed = new boolean[allMaterials.length];
        for (TargetRule rule : rules) {
            for (String raw : rule.targets()) {
                String token = raw.strip();
                if ("@villager".equalsIgnoreCase(token)) {
                    if (!villagerSet) {
                        villager = rule.permission();
                        villagerSet = true;
                    }
                } else if (token.startsWith("#")) {
                    applyTag(ActionSlot.OPEN_CONTAINER, token.substring(1).toLowerCase(Locale.ROOT), true, rule, containerBlocks, null, claimed, diag);
                } else if (token.indexOf('*') >= 0) {
                    applyWildcard(ActionSlot.OPEN_CONTAINER, token.toUpperCase(Locale.ROOT), allMaterials, true, rule, containerBlocks, null, claimed, diag);
                } else if (!tryClaimEntityOrMaterial(token, rule, entityIndex, containerEntities, containerBlocks, claimed)) {
                    report(diag, ActionSlot.OPEN_CONTAINER, "Unknown container target '" + token + "'");
                }
            }
        }
        return villager;
    }

    private static boolean tryClaimEntityOrMaterial(
            String token, TargetRule rule, Map<String, EntityType> entityIndex,
            @Nullable FlagPair[] entityTable, @Nullable FlagPair[] blockTable, boolean[] claimed
    ) {
        EntityType entity = lookupEntity(token, entityIndex);
        if (entity != null) {
            if (entityTable[entity.ordinal()] == null) entityTable[entity.ordinal()] = rule.permission();
            return true;
        }
        Material mat = Material.matchMaterial(token);
        if (mat != null && matchesSlotKind(mat, true)) {
            claimMaterial(mat, rule, blockTable, null, claimed);
            return true;
        }
        return false;
    }

    private static void claimEntity(
            ActionSlot slot, String raw, FlagPair perm, Map<String, EntityType> entityIndex,
            @Nullable FlagPair[] table, @Nullable ConfigDiagnostics diag
    ) {
        EntityType type = lookupEntity(raw, entityIndex);
        if (type == null) {
            report(diag, slot, "Unknown entity target '" + raw + "' in slot '" + slot.yamlKey() + "'");
            return;
        }
        if (table[type.ordinal()] == null) table[type.ordinal()] = perm;
    }

    private static @Nullable EntityType lookupEntity(String raw, Map<String, EntityType> entityIndex) {
        String clean = raw.strip().toUpperCase(Locale.ROOT);
        if (clean.startsWith("MINECRAFT:")) clean = clean.substring("MINECRAFT:".length());
        return entityIndex.get(clean);
    }

    private static void report(@Nullable ConfigDiagnostics diag, ActionSlot slot, String message) {
        if (diag != null) diag.error(SourceSpan.UNKNOWN, slot.yamlKey(), message);
    }
}
