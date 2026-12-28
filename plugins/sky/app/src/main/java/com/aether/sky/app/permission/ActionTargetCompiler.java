package com.aether.sky.app.permission;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.app.permission.ActionTargetClassifier.CustomMatcher;
import com.aether.sky.app.permission.ActionTargetClassifier.CustomTables;
import com.aether.sky.app.permission.ActionTargetClassifier.EntityTables;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.ActionTargetClassifier.Match;
import com.aether.sky.app.permission.ActionTargetClassifier.MaterialTables;
import com.aether.sky.app.permission.ActionTargetClassifier.PrefixRule;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import com.aether.sky.app.policy.ProtectionRuleConfig.FlagPair;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Binds flags and compiles target arrays and ordered custom prefix rules. */
final class ActionTargetCompiler {

    private record TargetRule(List<String> targets, Match permission) {}

    private final Map<String, Flag> flags;
    private final Map<ActionSlot, List<TargetRule>> rules = new EnumMap<>(ActionSlot.class);

    private ActionTargetCompiler(ProtectionRuleConfig config, Map<String, Flag> flags) {
        this.flags = flags;
        for (ActionSlot slot : ActionSlot.values()) {
            List<TargetRule> bound = new ArrayList<>();
            for (var rule : config.rulesFor(slot)) {
                bound.add(new TargetRule(rule.targets(), bindRule(config.defaults().vanilla(), slot, rule.permission(), bound.size())));
            }
            rules.put(slot, bound);
        }
    }

    private Flag require(String key, boolean rule) {
        Flag flag = flags.get(key);
        if (flag == null || flag.rule() != rule) throw new IllegalArgumentException("Invalid protection key: " + key);
        return flag;
    }

    private Match bindRule(ProtectionRuleConfig.VanillaDefaults defaults, ActionSlot slot, FlagPair pair, int order) {
        if (!pair.primary().equalsIgnoreCase("none") && !pair.primary().equalsIgnoreCase("off")) return bind(pair, order);
        if (pair.secondary() != null || pair.rule() != null) throw new IllegalArgumentException("Invalid exemption: " + pair);
        return switch (slot) {
            case BREAK -> bind(defaults.breakBlock(), order);
            case PLACE -> bind(defaults.placeBlock(), order);
            case INTERACT_BLOCK, PHYSICAL, PROJECTILE_HITS, PROJECTILE_TAGS, BUCKET_RULES, USE_ITEM, OPEN_CONTAINER ->
                    new Match(require("interact", false), null, null, order, true);
            default -> throw new IllegalArgumentException("Cannot exempt " + slot);
        };
    }

    private Match bind(FlagPair pair, int order) {
        return new Match(require(pair.primary(), false),
                pair.secondary() == null ? null : require(pair.secondary(), false),
                pair.rule() == null ? null : require(pair.rule(), true), order, false);
    }

    private Match[] fixed() {
        Key[] keys = Key.values();
        Match[] table = new Match[keys.length];
        for (Key key : keys) {
            var flag = Objects.requireNonNull(flags.get(key.name().toLowerCase(Locale.ROOT)));
            table[key.ordinal()] = new Match(flag, null, null, Integer.MAX_VALUE, false);
        }
        return table;
    }

    static ActionTargetClassifier compile(ProtectionRuleConfig config, Map<String, Flag> flags, ConfigDiagnostics diag) {
        return new ActionTargetCompiler(config, flags).tables(config.defaults(), diag);
    }

    private ActionTargetClassifier tables(ProtectionRuleConfig.Defaults defs, ConfigDiagnostics diag) {
        var vd = defs.vanilla();
        var defaults = new EnumMap<ActionSlot, Match>(ActionSlot.class);
        defaults.put(ActionSlot.BREAK, bind(vd.breakBlock(), Integer.MAX_VALUE));
        defaults.put(ActionSlot.PLACE, bind(vd.placeBlock(), Integer.MAX_VALUE));
        defaults.put(ActionSlot.INTERACT_BLOCK, bind(vd.interactBlock(), Integer.MAX_VALUE));
        defaults.put(ActionSlot.PHYSICAL, bind(vd.physical(), Integer.MAX_VALUE));
        defaults.put(ActionSlot.INTERACT_ENTITY, bind(vd.interactEntity(), Integer.MAX_VALUE));
        defaults.put(ActionSlot.DAMAGE_ENTITY, bind(vd.damageEntity(), Integer.MAX_VALUE));
        defaults.put(ActionSlot.OPEN_CONTAINER, bind(vd.openContainer(), Integer.MAX_VALUE));
        Material[] allMaterials = Material.values();
        int matCount = allMaterials.length;

        Match[] breakTable = filled(matCount, defaults.get(ActionSlot.BREAK));
        Match[] placeTable = filled(matCount, defaults.get(ActionSlot.PLACE));
        @Nullable Match[] interactTable = new Match[matCount];
        Match[] physicalTable = filled(matCount, defaults.get(ActionSlot.PHYSICAL));
        @Nullable Match[] useItemTable = new Match[matCount];
        @Nullable Match[] containerBlockTable = new Match[matCount];

        CustomMatcher breakCustom = compileMaterialSlot(ActionSlot.BREAK, rules.get(ActionSlot.BREAK), allMaterials, breakTable, diag);
        CustomMatcher placeCustom = compileMaterialSlot(ActionSlot.PLACE, rules.get(ActionSlot.PLACE), allMaterials, placeTable, diag);
        CustomMatcher interactCustom = compileMaterialSlot(ActionSlot.INTERACT_BLOCK, rules.get(ActionSlot.INTERACT_BLOCK), allMaterials, interactTable, diag);
        CustomMatcher physicalCustom = compileMaterialSlot(ActionSlot.PHYSICAL, rules.get(ActionSlot.PHYSICAL), allMaterials, physicalTable, diag);
        CustomMatcher useItemCustom = compileMaterialSlot(ActionSlot.USE_ITEM, rules.get(ActionSlot.USE_ITEM), allMaterials, useItemTable, diag);

        var hits = new ArrayList<>(rules.get(ActionSlot.PROJECTILE_HITS));
        hits.addAll(rules.get(ActionSlot.PROJECTILE_TAGS));
        var projectiles = new Match[matCount];
        var buckets = new Match[matCount];
        compileMaterialSlot(ActionSlot.PROJECTILE_HITS, hits, allMaterials, projectiles, diag);
        compileMaterialSlot(ActionSlot.BUCKET_RULES, rules.get(ActionSlot.BUCKET_RULES), allMaterials, buckets, diag);
        EntityTables entityTables = compileEntities(defaults.get(ActionSlot.OPEN_CONTAINER), allMaterials, containerBlockTable, diag);
        return new ActionTargetClassifier(
                defaults, customDefaults(defs.custom()), fixed(), candidates(),
                new MaterialTables(breakTable, placeTable, interactTable, physicalTable, useItemTable, projectiles, buckets, containerBlockTable),
                entityTables,
                new CustomTables(breakCustom, placeCustom, interactCustom, physicalCustom, useItemCustom));
    }

    private Map<ActionSlot, List<Match>> candidates() {
        var candidates = new EnumMap<ActionSlot, List<Match>>(ActionSlot.class);
        rules.forEach((slot, targets) -> candidates.put(slot, targets.stream().map(TargetRule::permission).toList()));
        return candidates;
    }

    private Map<ProtectionAction, Match> customDefaults(ProtectionRuleConfig.CustomDefaults cd) {
        var table = new EnumMap<ProtectionAction, Match>(ProtectionAction.class);
        table.put(ProtectionAction.CUSTOM_BLOCK_PLACE, bind(cd.customBlockPlace(), Integer.MAX_VALUE));
        table.put(ProtectionAction.CUSTOM_BLOCK_BREAK, bind(cd.customBlockBreak(), Integer.MAX_VALUE));
        table.put(ProtectionAction.CUSTOM_BLOCK_INTERACT, bind(cd.customBlockInteract(), Integer.MAX_VALUE));
        table.put(ProtectionAction.FURNITURE_PLACE, bind(cd.furniturePlace(), Integer.MAX_VALUE));
        table.put(ProtectionAction.FURNITURE_BREAK, bind(cd.furnitureBreak(), Integer.MAX_VALUE));
        table.put(ProtectionAction.FURNITURE_INTERACT, bind(cd.furnitureInteract(), Integer.MAX_VALUE));
        return table;
    }

    private static Match[] filled(int len, Match fallback) {
        Match[] arr = new Match[len];
        Arrays.fill(arr, fallback);
        return arr;
    }

    private static CustomMatcher compileMaterialSlot(
            ActionSlot slot, List<TargetRule> rules, Material[] all,
            @Nullable Match[] table, @Nullable ConfigDiagnostics diag
    ) {
        if (rules.isEmpty()) return CustomMatcher.EMPTY;
        boolean[] claimed = new boolean[all.length];
        Map<String, Match> exact = new HashMap<>();
        List<PrefixRule> prefixes = new ArrayList<>();
        for (TargetRule rule : rules) {
            for (String raw : rule.targets()) {
                String token = raw.strip();
                if (token.isEmpty()) throw new IllegalArgumentException("Empty target for " + slot);
                compileMaterialToken(slot, token, all, slot.isBlockTarget(), rule, table, claimed, exact, prefixes, diag);
            }
        }
        if (exact.isEmpty() && prefixes.isEmpty()) return CustomMatcher.EMPTY;
        if (slot == ActionSlot.BUCKET_RULES || slot == ActionSlot.PROJECTILE_HITS) {
            report(diag, slot, "Only vanilla materials and tags are supported");
        }
        return new CustomMatcher(Map.copyOf(exact), prefixes.toArray(PrefixRule[]::new));
    }

    private static void compileMaterialToken(
            ActionSlot slot, String token, Material[] all, boolean blockOnly, TargetRule rule,
            @Nullable Match[] table, boolean[] claimed,
            Map<String, Match> exact, List<PrefixRule> prefixes, @Nullable ConfigDiagnostics diag
    ) {
        String lower = token.toLowerCase(Locale.ROOT);
        if (blockOnly && (lower.startsWith("block:") || lower.startsWith("furniture:"))) {
            int colon = lower.indexOf(':');
            recordCustom(slot, lower.substring(colon + 1), rule.permission(), exact, prefixes, diag);
        } else if (!blockOnly && lower.startsWith("item:")) {
            recordCustom(slot, lower.substring("item:".length()), rule.permission(), exact, prefixes, diag);
        } else if (lower.startsWith("block:") || lower.startsWith("item:") || lower.startsWith("furniture:")) {
            report(diag, slot, "Incompatible custom target prefix '" + token + "' in slot '" + slot.yamlKey() + "'");
        } else if (lower.startsWith("#")) {
            applyTag(slot, lower.substring(1), blockOnly, rule, table, claimed, diag);
        } else if (token.indexOf('*') >= 0) {
            applyWildcard(slot, token.toUpperCase(Locale.ROOT), all, blockOnly, rule, table, claimed, diag);
        } else {
            applyExactMaterial(slot, token, blockOnly, rule, table, claimed, diag);
        }
    }

    private static void recordCustom(
            ActionSlot slot, String id, Match permission, Map<String, Match> exact,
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
            for (PrefixRule earlier : prefixes) {
                if (id.startsWith(earlier.prefix())) return;
            }
            exact.putIfAbsent(id, permission);
        }
    }

    private static void applyTag(
            ActionSlot slot, String rawKey, boolean blockOnly, TargetRule rule,
            @Nullable Match[] table, boolean[] claimed,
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
        for (Material m : tag.getValues()) claimMaterial(m, rule, table, claimed);
    }

    private static void applyWildcard(
            ActionSlot slot, String pattern, Material[] all, boolean blockOnly, TargetRule rule,
            @Nullable Match[] table, boolean[] claimed,
            @Nullable ConfigDiagnostics diag
    ) {
        boolean matched = false;
        for (Material m : all) {
            if (!matchesSlotKind(m, blockOnly)) continue;
            if (ProtectionRuleConfig.matchesGlob(m.name(), pattern)) {
                claimMaterial(m, rule, table, claimed);
                matched = true;
            }
        }
        if (!matched) report(diag, slot, "Wildcard target '" + pattern + "' matched no materials");
    }

    private static void applyExactMaterial(
            ActionSlot slot, String token, boolean blockOnly, TargetRule rule,
            @Nullable Match[] table, boolean[] claimed,
            @Nullable ConfigDiagnostics diag
    ) {
        Material m = Material.matchMaterial(token);
        if (m == null || (blockOnly && !matchesSlotKind(m, true))) {
            report(diag, slot, "Unknown material target '" + token + "' in slot '" + slot.yamlKey() + "'");
            return;
        }
        claimMaterial(m, rule, table, claimed);
    }

    private static boolean matchesSlotKind(Material m, boolean blockOnly) {
        if (m.name().startsWith("LEGACY_")) return false;
        if (Bukkit.getServer() == null) return true;
        return blockOnly ? m.isBlock() : m.isItem();
    }

    private static void claimMaterial(
            Material m, TargetRule rule, @Nullable Match[] table,
            boolean[] claimed
    ) {
        int ord = m.ordinal();
        if (claimed[ord]) return;
        claimed[ord] = true;
        table[ord] = rule.permission();
    }

    private EntityTables compileEntities(
            Match fallback, Material[] allMaterials,
            @Nullable Match[] containerBlocks, @Nullable ConfigDiagnostics diag
    ) {
        EntityType[] allEntities = EntityType.values();
        Map<String, EntityType> entityIndex = new HashMap<>(allEntities.length * 2);
        for (EntityType type : allEntities) entityIndex.put(type.name(), type);
        @Nullable Match[] interact = new Match[allEntities.length];
        @Nullable Match[] damage = new Match[allEntities.length];
        @Nullable Match[] containerEntities = new Match[allEntities.length];
        @Nullable Match[] interactArchetypes = compileInteractEntities(
                rules.get(ActionSlot.INTERACT_ENTITY), entityIndex, interact, diag);
        Match hangingDamage = compileDamageEntities(rules.get(ActionSlot.DAMAGE_ENTITY), entityIndex, damage, diag);
        Match villagerContainer = compileOpenContainers(
                rules.get(ActionSlot.OPEN_CONTAINER), fallback, entityIndex, containerEntities,
                allMaterials, containerBlocks, diag);
        return new EntityTables(interact, damage, containerEntities,
                interactArchetypes[0], interactArchetypes[1], hangingDamage, villagerContainer);
    }

    private static @Nullable Match[] compileInteractEntities(
            List<TargetRule> rules, Map<String, EntityType> entityIndex,
            @Nullable Match[] interact, @Nullable ConfigDiagnostics diag
    ) {
        @Nullable Match[] archetypes = new Match[2];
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

    private static @Nullable Match compileDamageEntities(
            List<TargetRule> rules, Map<String, EntityType> entityIndex,
            @Nullable Match[] damage, @Nullable ConfigDiagnostics diag
    ) {
        Match hanging = null;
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

    private static Match compileOpenContainers(
            List<TargetRule> rules, Match fallback, Map<String, EntityType> entityIndex,
            @Nullable Match[] containerEntities, Material[] allMaterials,
            @Nullable Match[] containerBlocks, @Nullable ConfigDiagnostics diag
    ) {
        Match villager = fallback;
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
                    applyTag(ActionSlot.OPEN_CONTAINER, token.substring(1).toLowerCase(Locale.ROOT), true, rule, containerBlocks, claimed, diag);
                } else if (token.indexOf('*') >= 0) {
                    applyWildcard(ActionSlot.OPEN_CONTAINER, token.toUpperCase(Locale.ROOT), allMaterials, true, rule, containerBlocks, claimed, diag);
                } else if (!tryClaimEntityOrMaterial(token, rule, entityIndex, containerEntities, containerBlocks, claimed)) {
                    report(diag, ActionSlot.OPEN_CONTAINER, "Unknown container target '" + token + "'");
                }
            }
        }
        return villager;
    }

    private static boolean tryClaimEntityOrMaterial(
            String token, TargetRule rule, Map<String, EntityType> entityIndex,
            @Nullable Match[] entityTable, @Nullable Match[] blockTable, boolean[] claimed
    ) {
        EntityType entity = lookupEntity(token, entityIndex);
        if (entity != null) {
            if (entityTable[entity.ordinal()] == null) entityTable[entity.ordinal()] = rule.permission();
            return true;
        }
        Material mat = Material.matchMaterial(token);
        if (mat != null && matchesSlotKind(mat, true)) {
            claimMaterial(mat, rule, blockTable, claimed);
            return true;
        }
        return false;
    }

    private static void claimEntity(
            ActionSlot slot, String raw, Match perm, Map<String, EntityType> entityIndex,
            @Nullable Match[] table, @Nullable ConfigDiagnostics diag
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
