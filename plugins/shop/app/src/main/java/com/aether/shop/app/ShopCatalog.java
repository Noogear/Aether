package com.aether.shop.app;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.math.MoneyMath128;
import com.aether.engine.item.Materials;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.shop.api.MarketQuote.FundingMode;
import com.aether.shop.domain.*;
import com.aether.shop.domain.RecipeGraphEngine.*;
import org.jspecify.annotations.Nullable;

import java.util.*;
import static com.aether.core.config.YamlCodec.*;

/** 目录整轮发布。原子的价格和配方商品使用同一个报价入口。 */
record ShopCatalog(UUID epoch, Map<String, Product> products, List<String> keys, Map<String, List<Plan>> plans,
                   Map<String, String> sellByItem, boolean observesRecipes) {
    int minimumBatch(String key, int limit) {
        int first = 0;
        for (var plan : plans.get(key)) {
            int step = plan.batch(limit);
            if (step == 1) return 1;
            if (step > 0 && (first == 0 || step < first)) first = step;
        }
        return first;
    }

    // 每条配方的完整批次取并集。库存、条件与价格在询价时统一复核。
    BitSet batches(String key, int limit) {
        var values = new BitSet(limit + 1);
        for (var plan : plans.get(key)) {
            int step = plan.batch(limit);
            if (step == 0) continue;
            for (int n = step; n <= limit; n += step) values.set(n);
        }
        return values;
    }

    boolean sellable(String key, int count) {
        return count > 0 && saleBatch(key, count, 0) == count;
    }

    // 全选取不超过库存的最大整批。逐次增加时取所有可出售配方中紧邻的下一个合法数量。
    int saleBatch(String key, int available, int next) {
        if (available <= 0) return 0;
        int best = 0;
        for (var route : plans.get(key)) {
            if (!route.safeSell()) continue;
            int step = route.batch(available);
            if (step == 0) continue;
            if (next == 0) best = Math.max(best, available / step * step);
            else {
                int amount = (next + step - 1) / step * step;
                if (amount <= available && (best == 0 || amount < best)) best = amount;
            }
        }
        return best;
    }

    record Source(String pool, long initial, Map<String, Long> buy, Map<String, Long> sell, LiquidityPool model) {
        Source {
            if (pool.isBlank() || pool.length() > 100) throw new IllegalArgumentException("Invalid pool");
            buy = Map.copyOf(buy);
            sell = Map.copyOf(sell);
            if (spreadInverted(sell, buy)) throw new IllegalArgumentException("Inverted spread " + pool);
        }
    }

    /** 统一买卖价差防倒挂判据：卖出净收益支配买入成本，或同币种集合内任一币种卖出高于买入。 */
    static <K> boolean spreadInverted(Map<K, Long> sell, Map<K, Long> buy) {
        if (dominates(sell, buy)) return true;
        if (buy.keySet().equals(sell.keySet())) {
            for (var entry : sell.entrySet()) {
                if (entry.getValue() > buy.getOrDefault(entry.getKey(), 0L)) return true;
            }
        }
        return false;
    }

    static <K> boolean dominates(Map<K, Long> income, Map<K, Long> cost) {
        boolean higher = income.size() > cost.size();
        for (var entry : cost.entrySet()) {
            long payout = income.getOrDefault(entry.getKey(), 0L);
            if (payout < entry.getValue()) return false;
            higher |= payout > entry.getValue();
        }
        return higher;
    }

    /** 同组商品按固定槽号抽取，结果只取决于种子和窗口起点，重启或重载不会重新开奖。 */
    record Rotation(int slot, int slots, int picks, long seed, boolean blackMarket) {
        Rotation {
            if (slot < 0 || slot >= slots || picks < 1 || picks > slots) throw new IllegalArgumentException("Invalid rotation");
        }

        boolean selected(RotationWindow.Period period) {
            int start = Math.floorMod(com.aether.core.math.SeedMath.mix(seed ^ period.start()), slots);
            return Math.floorMod(slot - start, slots) < picks;
        }
    }

    record Policy(RotationWindow window, long buyLimit, long sellLimit, @Nullable ProgressiveSellSchedule schedule,
                  long contractTarget, int bonusBps, @Nullable Rotation rotation, int stageBonusBps) {
        Policy {
            if (contractTarget == 0 && (bonusBps > 0 || rotation != null && !rotation.blackMarket())) {
                throw new IllegalArgumentException("Contract rotation or bonus needs a target");
            }
        }
        long maximum(boolean buy, @Nullable Integer stage) {
            long base = buy ? buyLimit : sellLimit;
            if (stageBonusBps == 0) return base;
            if (stage == null || stage < 0) throw new StaleOffer("unresolved stage");
            if (base == Long.MAX_VALUE) return base;
            long factor = MoneyMath128.BPS_ONE + (long) stage * stageBonusBps;
            return MoneyMath128.multiplyBps(base, factor, MoneyMath128.Rounding.FLOOR);
        }

        boolean blackMarket() { return rotation != null && rotation.blackMarket(); }
        boolean selected(RotationWindow.Period period) { return rotation == null || rotation.selected(period); }

        String contractKey(String product, RotationWindow.Period period) {
            return "contract/" + product + "/" + period.start() + "/" + period.end();
        }
    }
    record Product(String item, FundingMode funding, int taxPpm, Node node, @Nullable Source source, @Nullable Policy policy,
                   List<ShopRewards.Rule> onBuy, List<ShopRewards.Rule> onSell) {
        boolean blackMarket() { return policy != null && policy.blackMarket(); }

        boolean publicPrice(boolean buy, long now) {
            return source != null && source.model().curve().publicPrice() && node.condition() == ConditionExpr.ALWAYS_TRUE
                    && visible(now) && (buy || policy == null || policy.bonusBps() == 0);
        }

        boolean visible(long now) {
            return !blackMarket() || policy.selected(policy.window().at(now));
        }
    }

    private static final YamlCodec<Choice> SLOT = YamlCodec.record(STRING_LIST.required("any-of"),
            longRange(1, Integer.MAX_VALUE).required("count"), Choice::new);
    private static final YamlCodec<Recipe> RECIPE = YamlCodec.record(NON_BLANK_STRING.required("id"),
            listOf(SLOT).required("inputs"), intRange(1, Integer.MAX_VALUE).required("yield"),
            ConditionExpr.codec(null).optional("when", ConditionExpr.ALWAYS_TRUE), BOOL.required("safe-sell"),
            (id, slots, yield, gate, safe) -> new Recipe(id, slots, yield, gate, safe, List.of()));

    static YamlCodec<ShopCatalog> codec(CurrencyRegistry registry) {
        var prices = mapOf(longRange(1, Long.MAX_VALUE))
                .validate(map -> !map.isEmpty() && map.keySet().stream().allMatch(k -> {
                    var currency = registry.find(k);
                    return currency != null && currency.id().code().equals(k);
                }), "Expected declared currency codes and positive amounts");
        YamlCodec<Product> product = mapping("Expected product", r -> {
            var item = r.req("item", NON_BLANK_STRING.map(ShopCatalog::item));
            var funding = r.req("funding", enumOf(FundingMode.class));
            var tax = r.req("tax-ppm", intRange(0, MoneyMath128.PPM_ONE - 1));
            var gate = r.opt("when", ConditionExpr.codec(null), ConditionExpr.ALWAYS_TRUE);
            var stage = r.optNullable("min-stage", intRange(0, Integer.MAX_VALUE));
            if (stage != null) gate = new ConditionExpr.And(gate,
                    ConditionExpr.parse("{var.resolved} == true && {var.stage} >= " + stage));
            var recipes = r.opt("recipes", listOf(RECIPE), List.of());
            var policy = r.optNullable("limits", MarketCodecs.policy(registry));
            var onBuy = r.opt("on-buy", listOf(ShopRewards.RULE), List.of());
            var onSell = r.opt("on-sell", listOf(ShopRewards.RULE), List.of());
            var source = recipes.isEmpty() ? source(r, prices) : null;
            r.rejectUnknownKeys();
            if (r.hasErrors()) return null;
            if (stage == null && (source != null && source.model().curve().requiresStage()
                    || policy != null && policy.stageBonusBps() > 0)) {
                gate = new ConditionExpr.And(gate, ConditionExpr.parse("{var.resolved} == true"));
            }
            return new Product(item, funding, tax, new Node(gate, recipes), source, policy, List.copyOf(onBuy), List.copyOf(onSell));
        });
        return mapOf(product).map(products -> compile(products, false)).strictRecords();
    }

    private static @Nullable Source source(YamlFieldReader r, YamlCodec<Map<String, Long>> prices) {
        var pool = r.req("pool", NON_BLANK_STRING);
        var initial = r.req("initial-stock", longRange(0, Long.MAX_VALUE));
        var buy = r.req("buy", prices);
        var sell = r.req("sell", prices);
        var model = r.opt("curve", MarketCodecs.MODEL, new LiquidityPool(Flat.INSTANCE, 1));
        return r.hasErrors() ? null : new Source(pool, initial, buy, sell, model);
    }

    static ShopCatalog compile(Map<String, Product> entries, boolean observesRecipes) {
        var pools = new HashMap<String, Source>();
        var graph = new LinkedHashMap<String, Node>();
        entries.forEach((key, product) -> {
            if (!validKey(key)) throw new IllegalArgumentException("Invalid product id " + key);
            var ids = new HashSet<String>();
            for (var recipe : product.node().recipes()) {
                if (!validKey(recipe.id()) || !ids.add(recipe.id())) throw new IllegalArgumentException("Invalid recipe id " + key);
            }
            graph.put(key, product.node());
            var source = product.source();
            validateContract(key, product, source);
            if (source == null) return;
            var previous = pools.putIfAbsent(source.pool(), source);
            if (previous != null) validatePool(key, previous, source);
        });
        var plans = RecipeGraphEngine.compile(graph, 4096);
        plans.forEach((key, routes) -> validateRoutes(key, routes, entries));
        var sales = new HashMap<String, String>();
        entries.forEach((key, product) -> {
            var material = Materials.match(product.item());
            String item = material == null ? product.item() : material.name();
            // 同一物品对应多个合约时须由玩家显式选择，自动出售不猜测合约。
            sales.merge(item, key, (first, second) -> "");
        });
        sales.values().removeIf(String::isEmpty);
        return new ShopCatalog(UUID.randomUUID(), Map.copyOf(entries), List.copyOf(entries.keySet()), plans, Map.copyOf(sales), observesRecipes);
    }

    private static void validateContract(String key, Product product, @Nullable Source source) {
        if (product.policy() == null || product.policy().bonusBps() <= 0) return;
        if (source == null) throw new IllegalArgumentException("Contract bonus requires a direct price");
        var adjustedSell = new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<String>(source.sell().size());
        source.sell().forEach((code, price) -> adjustedSell.put(code,
                MoneyMath128.multiplyBps(price, MoneyMath128.BPS_ONE + product.policy().bonusBps(), MoneyMath128.Rounding.CEIL)));
        if (spreadInverted(adjustedSell, source.buy())) throw new IllegalArgumentException("Contract spread " + key);
    }

    private static void validatePool(String key, Source previous, Source source) {
        if (previous.initial() != source.initial() || previous.model().shortageMs() != source.model().shortageMs()
                || previous.model().surplusMs() != source.model().surplusMs()
                || source.model().shortageMs() > 0 && previous.model().median() != source.model().median()) {
            throw new IllegalArgumentException("Conflicting stock " + key);
        }
    }

    private static void validateRoutes(String key, List<Plan> routes, Map<String, Product> entries) {
        var product = entries.get(key);
        for (var plan : routes) {
            var pools = new HashMap<String, String>();
            boolean primary = false;
            var policy = product.policy();
            for (var part : plan.ingredients()) {
                var atom = entries.get(part.key());
                var source = Objects.requireNonNull(atom.source());
                if (!key.equals(part.key()) && atom.blackMarket()) {
                    throw new IllegalArgumentException("Black market ingredient outside its rotation " + part.key());
                }
                if (pools.put(source.pool(), part.key()) != null) throw new IllegalArgumentException("Two prices for " + source.pool());
                if (policy != null && policy.schedule() != null && source.sell().containsKey(policy.schedule().primary())) primary = true;
                verifyFunding(product, atom, part.key());
            }
            if (policy != null && policy.schedule() != null && !primary) throw new IllegalArgumentException("Missing tier currency " + key);
        }
    }

    private static void verifyFunding(Product product, Product atom, String key) {
        if (atom.funding() == FundingMode.WALLET_ONLY && product.funding() != FundingMode.WALLET_ONLY) {
            throw new IllegalArgumentException("Wallet-only ingredient " + key);
        }
    }

    private static boolean validKey(String key) {
        return !key.isBlank() && key.length() <= 96 && key.chars().allMatch(c ->
                com.mojang.brigadier.StringReader.isAllowedInUnquotedString((char) c));
    }

    private static String item(String key) {
        var spec = com.aether.engine.item.ItemSpec.fromToken(key);
        if (spec.customItemId() != null) return spec.customItemId();
        if (Materials.isAir(spec.material())) throw new IllegalArgumentException("Air cannot be traded");
        return spec.material().name();
    }
}
