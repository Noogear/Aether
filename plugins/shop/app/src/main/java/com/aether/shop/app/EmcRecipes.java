package com.aether.shop.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.item.Materials;
import com.aether.shop.api.MarketQuote.FundingMode;
import com.aether.shop.domain.MissingAtomAdvisor;
import com.aether.shop.domain.RecipeGraphEngine.*;
import org.jspecify.annotations.Nullable;

import java.util.*;

import static com.aether.core.config.YamlCodec.*;

/** 显式导入的配方与手写商品共用编译入口。快照中不保留任何服务端物品或注册表引用。 */
record EmcRecipes(Settings settings, Map<String, Captured> recipes) {
    enum Action { KEEP, DAMAGE, REPLACE }
    record Rule(Action action, String item, int amount) {}
    record Part(String item, int durability, @Nullable String remainder, int count) {}
    record Captured(String output, int yield, List<List<Part>> slots) {}
    record Settings(Map<String, String> imports, Map<String, Map<String, Rule>> rules, List<String> excluded, boolean scan) {}

    private static final YamlCodec<Rule> RULE = mapping("Expected verified remainder", r -> {
        var action = r.req("action", enumOf(Action.class));
        r.req("verified", BOOL.validate(Boolean::booleanValue, "Remainder must be verified"));
        var amount = intRange(1, Integer.MAX_VALUE);
        var item = action == Action.REPLACE ? r.req("item", NON_BLANK_STRING) : "";
        Integer count = action == Action.KEEP ? Integer.valueOf(0) : r.req(action == Action.REPLACE ? "count" : "amount", amount);
        r.rejectUnknownKeys();
        return r.hasErrors() ? null : new Rule(action, item, count);
    });
    static final YamlCodec<Settings> CODEC = YamlCodec.record(mapOf(NON_BLANK_STRING).required("imports"),
            mapOf(mapOf(RULE)).required("recipe-remainders"), STRING_LIST.required("excluded-atoms"),
            BOOL.optional("scan", false), Settings::new)
            .strictRecords();

    private static String canonical(String item) {
        var material = Materials.match(item);
        return material == null ? item : "minecraft:" + material.name().toLowerCase(Locale.ROOT);
    }

    private Map<String, String> names(ShopCatalog catalog) {
        var names = new HashMap<String, String>();
        catalog.sellByItem().forEach((item, name) -> names.put(canonical(item), name));
        settings.imports.forEach((name, key) -> {
            String output = recipes.get(key).output;
            if (names.putIfAbsent(output, name) != null) throw new IllegalArgumentException("Ambiguous result " + output);
        });
        return names;
    }

    ShopCatalog bind(ShopCatalog catalog, ConfigDiagnostics diagnostics) {
        if (!settings.imports.values().containsAll(settings.rules.keySet())) throw new IllegalArgumentException("Rule outside imports");
        if (settings.imports.isEmpty() && !settings.scan) return catalog;
        var entries = new LinkedHashMap<String, ShopCatalog.Product>();
        catalog.keys().forEach(key -> entries.put(key, catalog.products().get(key)));
        var names = names(catalog);
        settings.imports.forEach((name, key) -> {
            var recipe = recipes.get(key);
            var rule = new Binding(key, names, settings.rules.getOrDefault(key, Map.of()), diagnostics);
            var node = new Node(ConditionExpr.ALWAYS_TRUE, List.of(rule.bind(recipe)));
            var product = new ShopCatalog.Product(recipe.output, FundingMode.WALLET_ONLY, 0, node, null, null, List.of(), List.of());
            if (entries.putIfAbsent(name, product) != null) throw new IllegalArgumentException("Duplicate product " + name);
        });
        if (settings.scan) discover(entries, names, diagnostics);
        return ShopCatalog.compile(entries, true);
    }

    // 从已定价原子按层展开。只保留首个可解层的全部路线，逆合成不能反过来重定价原子。
    private void discover(Map<String, ShopCatalog.Product> entries, Map<String, String> names, ConfigDiagnostics diagnostics) {
        var known = new HashSet<String>();
        for (var entry : entries.entrySet()) {
            var item = canonical(entry.getValue().item());
            var policy = entry.getValue().policy();
            if (policy != null && policy.blackMarket()) continue;
            if (entry.getValue().source() != null && entry.getKey().equals(names.get(item))) known.add(item);
        }
        var reserved = new HashSet<String>();
        entries.values().forEach(product -> reserved.add(canonical(product.item())));
        var candidates = new TreeMap<>(recipes);
        while (true) {
            var layer = new TreeMap<String, List<Recipe>>();
            candidates.forEach((key, recipe) -> {
                if (reserved.contains(recipe.output) || !enumerable(recipe, known)) return;
                var alternatives = layer.computeIfAbsent(recipe.output, _ -> new ArrayList<>());
                var binding = new Binding(key, names, Map.of(), diagnostics);
                binding.bind(recipe);
                alternatives.add(new Recipe("scan" + alternatives.size(), binding.slots, recipe.yield,
                        ConditionExpr.ALWAYS_TRUE, false, binding.costs));
            });
            if (layer.isEmpty()) return;
            layer.forEach((output, routes) -> {
                String key = "emc." + output.replace(':', '.').replace('/', '.');
                var node = new Node(ConditionExpr.ALWAYS_TRUE, routes);
                var product = new ShopCatalog.Product(output, FundingMode.WALLET_ONLY, 0, node, null, null, List.of(), List.of());
                if (entries.putIfAbsent(key, product) != null) throw new IllegalArgumentException("Duplicate product " + key);
                names.put(output, key);
                reserved.add(output);
                known.add(output);
            });
        }
    }

    private static boolean enumerable(Captured recipe, Set<String> known) {
        for (var slot : recipe.slots) {
            for (var part : slot) {
                if (!known.contains(part.item) || part.remainder != null || part.durability != 0) return false;
            }
        }
        return true;
    }

    List<MissingAtomAdvisor.Advice> missing(ShopCatalog base) {
        var graph = new LinkedHashMap<String, List<String>>();
        var known = new HashSet<String>();
        base.sellByItem().keySet().forEach(item -> known.add(canonical(item)));
        recipes.forEach((key, recipe) -> {
            var needs = new ArrayList<String>();
            var rules = settings.rules.getOrDefault(key, Map.of());
            for (var slot : recipe.slots) {
                for (var part : slot) {
                    var rule = rules.get(part.item);
                    if (rule != null && rule.action == Action.KEEP) continue;
                    needs.add(part.item);
                    var returned = rule == null ? part.remainder : rule.action == Action.REPLACE ? rule.item : null;
                    if (returned != null) needs.add(returned);
                }
            }
            graph.computeIfAbsent(recipe.output, _ -> new ArrayList<>()).addAll(needs);
        });
        return MissingAtomAdvisor.rank(graph, known, Set.copyOf(settings.excluded), 5);
    }

    private static final class Binding {
        final String key;
        final Map<String, String> names;
        final Map<String, Rule> rules;
        final ConfigDiagnostics diagnostics;
        final Set<String> used = new HashSet<>();
        final List<Choice> slots = new ArrayList<>();
        final List<Adjustment> costs = new ArrayList<>();
        boolean safe = true;

        Binding(String key, Map<String, String> names, Map<String, Rule> rules, ConfigDiagnostics diagnostics) {
            this.key = key;
            this.names = names;
            this.rules = rules;
            this.diagnostics = diagnostics;
        }

        private String resolve(String item) {
            var name = names.get(item);
            if (name == null) throw new IllegalArgumentException(key + " requires a unique priced product for " + item);
            return name;
        }

        Recipe bind(Captured recipe) {
            for (var slot : recipe.slots) {
                if (slot.size() == 1) single(slot.getFirst());
                else alternatives(slot);
            }
            if (!used.containsAll(rules.keySet())) throw new IllegalArgumentException("Unused remainder override in " + key);
            return new Recipe("paper", slots, recipe.yield, ConditionExpr.ALWAYS_TRUE, safe, costs);
        }

        private void alternatives(List<Part> slot) {
            var options = new LinkedHashSet<String>();
            for (var part : slot) {
                if (rules.containsKey(part.item) || part.remainder != null) {
                    throw new IllegalArgumentException("Split material-dependent remainders into separate routes in " + key);
                }
                check(part);
                options.add(resolve(part.item));
            }
            slots.add(new Choice(List.copyOf(options), 1));
        }

        private void check(Part part) {
            if (part.durability == 0 && part.item.startsWith("minecraft:")) return;
            safe = false;
            diagnostics.warn((SourceSpan) null, "recipe-remainders." + key,
                    "Unverified tool or custom input " + part.item + " disables selling on this route");
        }

        private void single(Part part) {
            var rule = rules.get(part.item);
            if (rule == null) {
                check(part);
                if (part.remainder != null) rule = new Rule(Action.REPLACE, part.remainder, part.count);
            } else used.add(part.item);
            if (rule != null && rule.action == Action.KEEP) return;
            var name = resolve(part.item);
            if (rule != null && rule.action == Action.DAMAGE) {
                if (rule.amount > part.durability) throw new IllegalArgumentException("Invalid tool damage for " + key);
                costs.add(new Adjustment(new Ingredient(name, rule.amount, part.durability), true));
                return;
            }
            slots.add(new Choice(List.of(name), 1));
            if (rule != null) costs.add(new Adjustment(new Ingredient(resolve(rule.item), rule.amount, 1), false));
        }
    }
}
