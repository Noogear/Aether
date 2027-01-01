package com.aether.shop.domain;

import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ExecutionContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 只编译目录声明的产品。每个选择分支保留原子的合取条件，候选之间取析取。 */
public final class RecipeGraphEngine {
    /** 一个槽只消耗其中一种物品，数量表示每批所需件数。 */
    public record Choice(List<String> alternatives, long count) {
        public Choice {
            alternatives = List.copyOf(alternatives);
            if (alternatives.isEmpty() || count <= 0) throw new IllegalArgumentException("Invalid recipe slot");
        }
    }

    /** 估值项只参与报价。工具按耐久损耗计买价，剩余物按反向价格抵扣。 */
    public record Adjustment(Ingredient item, boolean wear) {}

    /** 每条配方可附加自己的条件。不可估值的工具或剩余物禁止沿依赖链出售。 */
    public record Recipe(String id, List<Choice> slots, int yield, ConditionExpr condition,
                         boolean safeSell, List<Adjustment> adjustments) {
        public Recipe {
            slots = List.copyOf(slots);
            adjustments = List.copyOf(adjustments);
            if (id.isBlank() || slots.isEmpty() || yield <= 0) throw new IllegalArgumentException("Invalid recipe");
        }
    }

    /** 无生产配方的节点是由库存池直接定价的原子。 */
    public record Node(ConditionExpr condition, List<Recipe> recipes) {
        public Node { recipes = List.copyOf(recipes); }
    }

    /** 原料数量是最简有理数，整笔订单必须能精确折合整数库存单位。 */
    public record Ingredient(String key, long numerator, long denominator) {
        public Ingredient {
            if (numerator <= 0 || denominator <= 0) throw new IllegalArgumentException("Invalid recipe ratio");
        }

        public long units(int quantity) {
            if (quantity % denominator != 0) throw new IllegalArgumentException("Incomplete recipe batch");
            return Math.multiplyExact(numerator, quantity / denominator);
        }

        private Ingredient scaled(long count, int yield) {
            return reduce(Math.multiplyExact(numerator, count), Math.multiplyExact(denominator, yield));
        }

        private Ingredient plus(Ingredient other) {
            long sum = Math.addExact(Math.multiplyExact(numerator, other.denominator),
                    Math.multiplyExact(other.numerator, denominator));
            return reduce(sum, Math.multiplyExact(denominator, other.denominator));
        }

        private Ingredient reduce(long a, long b) {
            long divisor = gcd(a, b);
            return new Ingredient(key, a / divisor, b / divisor);
        }
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long remainder = a % b;
            a = b;
            b = remainder;
        }
        return a;
    }

    /** 计划标识包含全部嵌套分支。确认阶段复用同一计划并重新检查全部条件。 */
    public record Plan(String id, List<Ingredient> ingredients, Set<ConditionExpr> requiredConditions, boolean safeSell,
                       List<Adjustment> adjustments) {
        public Plan {
            ingredients = List.copyOf(ingredients);
            requiredConditions = Set.copyOf(requiredConditions);
            adjustments = List.copyOf(adjustments);
        }

        /** 求满足所有原料和容器整除约束的最小批量，超出上限时没有合法交易。 */
        public int batch(int upper) {
            long multiple = 1;
            for (var item : ingredients) {
                multiple = lcm(multiple, item.denominator, upper);
                if (multiple == 0) return 0;
            }
            for (var term : adjustments) {
                if (!term.wear) multiple = lcm(multiple, term.item.denominator, upper);
                if (multiple == 0) return 0;
            }
            return (int) multiple;
        }

        private static long lcm(long left, long right, int upper) {
            long factor = left / gcd(left, right);
            return factor > upper / right ? 0 : factor * right;
        }

        public boolean allows(ExecutionContext context, boolean buy, int quantity) {
            if (quantity < 1 || !buy && !safeSell) return false;
            for (var ingredient : ingredients) if (quantity % ingredient.denominator != 0) return false;
            for (var term : adjustments) if (!term.wear && quantity % term.item.denominator != 0) return false;
            for (var gate : requiredConditions) if (!gate.test(context)) return false;
            return true;
        }
    }

    private final Map<String, Node> nodes;
    private final Map<String, List<Plan>> compiled = new HashMap<>();
    private final Map<String, Recipe> active = new LinkedHashMap<>();
    private final Set<String> cyclic = new HashSet<>();
    private final int maxPlans;

    private RecipeGraphEngine(Map<String, Node> nodes, int maxPlans) {
        this.nodes = nodes;
        this.maxPlans = maxPlans;
    }

    public static Map<String, List<Plan>> compile(Map<String, Node> nodes, int maxPlans) {
        if (maxPlans <= 0) throw new IllegalArgumentException("Invalid plan budget");
        var graph = new RecipeGraphEngine(nodes, maxPlans);
        var all = new LinkedHashMap<String, List<Plan>>();
        for (String key : nodes.keySet()) {
            var plans = graph.resolve(key);
            if (plans.isEmpty()) throw new IllegalArgumentException("Recipe has no priced route " + key);
            all.put(key, plans);
        }
        return Map.copyOf(all);
    }

    private List<Plan> resolve(String key) {
        var cached = compiled.get(key);
        if (cached != null) return cached;
        var node = nodes.get(key);
        if (node == null) throw new IllegalArgumentException("Missing ingredient " + key);
        if (active.containsKey(key)) {
            validateCycle(key);
            return List.of();
        }
        var plans = new ArrayList<Plan>();
        if (node.recipes.isEmpty()) {
            plans.add(new Plan(key, List.of(new Ingredient(key, 1, 1)), Set.of(node.condition), true, List.of()));
        }
        for (var recipe : node.recipes) {
            var gates = new HashSet<ConditionExpr>();
            gates.add(node.condition);
            gates.add(recipe.condition);
            var costs = new ArrayList<Adjustment>();
            for (var cost : recipe.adjustments) {
                var atom = nodes.get(cost.item.key);
                if (atom == null || !atom.recipes.isEmpty()) throw new IllegalArgumentException("Adjustment requires a direct pool");
                gates.add(atom.condition);
                costs.add(new Adjustment(cost.item.scaled(1, recipe.yield), cost.wear));
            }
            var seed = new Plan(key + "/" + recipe.id, List.of(), gates, recipe.safeSell, costs);
            active.put(key, recipe);
            var variants = List.of(seed);
            for (var choice : recipe.slots) variants = expand(variants, choice, recipe.yield);
            if (plans.size() + variants.size() > maxPlans) throw new IllegalArgumentException("Too many routes for " + key);
            plans.addAll(variants);
        }
        active.remove(key);
        var result = List.copyOf(plans);
        if (!cyclic.contains(key)) compiled.put(key, result);
        return result;
    }

    // 仅允许一元可逆压缩环。环内子问题依赖当前入口，不能缓存截断后的候选集。
    private void validateCycle(String start) {
        boolean inside = false;
        var ratio = new Ingredient(start, 1, 1);
        for (var edge : active.entrySet()) {
            if (edge.getKey().equals(start)) inside = true;
            if (!inside) continue;
            cyclic.add(edge.getKey());
            var recipe = edge.getValue();
            if (recipe.slots.size() != 1 || recipe.slots.getFirst().alternatives.size() != 1
                    || !recipe.adjustments.isEmpty()) throw new IllegalArgumentException("Non-reversible cycle " + start);
            ratio = ratio.scaled(recipe.slots.getFirst().count, recipe.yield);
        }
        if (ratio.numerator != ratio.denominator) throw new IllegalArgumentException("Unequal cycle " + start);
    }

    private List<Plan> expand(List<Plan> prior, Choice slot, int yield) {
        var next = new LinkedHashMap<String, Plan>();
        for (var key : slot.alternatives) {
            for (var variant : resolve(key)) {
                for (var prefix : prior) {
                    var combined = combine(prefix, variant, slot.count, yield);
                    next.put(combined.id, combined);
                    if (next.size() > maxPlans) throw new IllegalArgumentException("Too many choices for " + key);
                }
            }
        }
        return List.copyOf(next.values());
    }

    private static Plan combine(Plan prior, Plan part, long count, int yield) {
        var ingredients = new LinkedHashMap<String, Ingredient>();
        for (var item : prior.ingredients) ingredients.put(item.key, item);
        for (var item : part.ingredients) ingredients.merge(item.key, item.scaled(count, yield), Ingredient::plus);
        var gates = new HashSet<>(prior.requiredConditions);
        gates.addAll(part.requiredConditions);
        var costs = new ArrayList<>(prior.adjustments);
        for (var cost : part.adjustments) costs.add(new Adjustment(cost.item.scaled(count, yield), cost.wear));
        return new Plan(prior.id + "(" + part.id + ")", List.copyOf(ingredients.values()), gates,
                prior.safeSell && part.safeSell, costs);
    }
}
