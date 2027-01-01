package com.aether.shop.app;

import com.aether.core.db.SqlSession;
import com.aether.core.execution.ExecutionContext;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.shop.api.MarketQuote;
import com.aether.shop.api.MarketQuote.FundingMode;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.app.MarketResources.*;
import com.aether.shop.domain.PricingCurve;
import com.aether.shop.domain.MaxSellSolver;
import com.aether.shop.domain.RecipeGraphEngine.Plan;
import com.aether.shop.domain.TradePrice;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.*;

/** SQL 快照只在工作线程获取。选路、事件与提交复核使用同一份原料和额度快照。 */
record CompositePoolQuoter(ShopCatalog catalog, CurrencyRegistry currencies, Query query, Snapshot snapshot) {
    record Query(UUID operation, UUID player, String key, Side side, int count, long now, int online, @Nullable Integer stage) {
        boolean buy() { return side == Side.BUY; }
    }
    record Snapshot(Map<String, Stock> stocks, Usage buys, Usage sales, @Nullable Limit contract, long expires) {}
    record Offer(MarketQuote quote, MarketResources resources, Plan plan, Map<CurrencyId, Long> taxes) {}

    static CompositePoolQuoter load(SqlSession session, ShopCatalog catalog, CurrencyRegistry currencies, Query query) {
        var product = catalog.products().get(query.key());
        if (product == null) throw new StaleOffer(query.key());
        var stocks = stocks(session, catalog, query.key());
        var policy = product.policy();
        var period = policy == null ? null : policy.window().at(query.now());
        if (policy != null && policy.blackMarket() && !policy.selected(period)) throw new StaleOffer(query.key());
        String key = query.player() + "/" + query.key() + "/" + (period == null ? "all" : period.start() + "/" + period.end());
        var buys = MarketResources.usage(session, key + "/buy");
        var sells = MarketResources.usage(session, key + "/sell");
        Limit contract = null;
        if (!query.buy() && policy != null && policy.contractTarget() > 0 && policy.selected(period)) {
            var usage = MarketResources.usage(session, policy.contractKey(query.key(), period));
            contract = new Limit(usage, null, policy.contractTarget(), 0);
        }
        var snapshot = new Snapshot(stocks, buys, sells, contract, period == null ? Long.MAX_VALUE : period.end());
        return new CompositePoolQuoter(catalog, currencies, query, snapshot);
    }

    private static Map<String, Stock> stocks(SqlSession session, ShopCatalog catalog, String key) {
        var stocks = new HashMap<String, Stock>();
        for (var plan : catalog.plans().get(key)) {
            for (var part : plan.ingredients()) {
                var atom = Objects.requireNonNull(catalog.products().get(part.key()).source());
                stocks.computeIfAbsent(atom.pool(), id -> MarketResources.read(session, id, atom.initial()));
            }
            for (var term : plan.adjustments()) {
                var atom = Objects.requireNonNull(catalog.products().get(term.item().key()).source());
                stocks.computeIfAbsent(atom.pool(), id -> MarketResources.read(session, id, atom.initial()));
            }
        }
        return Map.copyOf(stocks);
    }

    private int upperBound(int capacity) {
        var policy = catalog.products().get(query.key()).policy();
        var contract = snapshot.contract();
        var usage = query.buy() ? snapshot.buys() : snapshot.sales();
        long personal = policy == null ? Long.MAX_VALUE : policy.maximum(query.buy(), query.stage()) - usage.count();
        long global = contract == null ? Long.MAX_VALUE : contract.maximum() - contract.observed().count();
        return (int) Math.max(0, Math.min(capacity, Math.min(personal, global)));
    }

    // 一个库存快照只读一次。这里筛选完整批次，不产生报价、事件、预留或交易。
    java.util.BitSet amounts(ExecutionContext context, int capacity) {
        int upper = upperBound(capacity);
        var allowed = new java.util.BitSet(upper + 1);
        if (upper == 0) return allowed;
        for (var plan : catalog.plans().get(query.key())) {
            int step = plan.batch(upper);
            if (step == 0 || !plan.allows(context, query.buy(), step)) continue;
            int max = step * MaxSellSolver.maximum(upper / step, n -> available(plan, n * step));
            for (int n = step; n <= max; n += step) allowed.set(n);
            if (allowed.cardinality() == upper) break;
        }
        return allowed;
    }

    CompositePoolQuoter withAmount(int count) {
        var next = new Query(query.operation(), query.player(), query.key(), query.side(), count,
                query.now(), query.online(), query.stage());
        return new CompositePoolQuoter(catalog, currencies, next, snapshot);
    }

    CompositePoolQuoter maximumSale(ExecutionContext context, int inBag) {
        if (query.buy() || inBag <= 0) throw new StaleOffer(query.key());
        int best = amounts(context, inBag).length() - 1;
        if (best < 0) throw new StaleOffer(query.key());
        return withAmount(best);
    }

    /** 候选数量和余量都遵守原整组路线的批量约束，低于最小批量时保留整组官店交易。 */
    @Nullable CompositePoolQuoter matchQuantity(ExecutionContext context, int wanted) {
        if (wanted >= query.count()) return this;
        var plan = select(context).plan();
        int multiple = plan.batch(wanted);
        if (multiple == 0) return null;
        int count = wanted / multiple * multiple;
        return withAmount(count);
    }

    Offer select(ExecutionContext context) {
        return select(context, true);
    }

    private Offer select(ExecutionContext context, boolean checkSpread) {
        var routes = catalog.plans().get(query.key());
        if (routes.size() == 1) {
            var only = routes.getFirst();
            if (!only.allows(context, query.buy(), query.count()) || !available(only, query.count())) throw new StaleOffer(query.key());
            var offer = price(only, MoneyMath128.BPS_ONE);
            if (checkSpread && !query.buy()) {
                var cost = oppositeAmounts(context);
                if (cost != null && ShopCatalog.spreadInverted(offer.quote().amounts(), cost)) throw new StaleOffer(query.key());
            }
            return offer;
        }
        return selectRoutes(context, routes, checkSpread);
    }

    Offer priceChecked(ExecutionContext context, Plan plan, int factor) {
        var offer = price(plan, factor);
        if (factor == MoneyMath128.BPS_ONE) return offer;
        var opposite = oppositeAmounts(context);
        if (opposite == null) return offer;
        var sell = query.buy() ? opposite : offer.quote().amounts();
        var buy = query.buy() ? offer.quote().amounts() : opposite;
        if (!ShopCatalog.spreadInverted(sell, buy)) return offer;
        return price(plan, SpreadClamp.clamp(mid -> tryAmounts(plan, mid), opposite, query.buy(), factor));
    }

    private @Nullable Map<CurrencyId, Long> tryAmounts(Plan plan, int factor) {
        try {
            var amounts = new Object2LongOpenHashMap<CurrencyId>(2);
            values(plan, amounts, null);
            adjust(catalog.products().get(query.key()), amounts, factor, query.buy() ? snapshot.buys() : snapshot.sales(), null);
            return amounts;
        } catch (StaleOffer | IllegalArgumentException unavailable) {
            return null;
        }
    }

    private Offer selectRoutes(ExecutionContext context, List<Plan> routes, boolean checkSpread) {
        var product = catalog.products().get(query.key());
        var usage = query.buy() ? snapshot.buys() : snapshot.sales();
        var cost = checkSpread && !query.buy() ? oppositeAmounts(context) : null;
        Plan best = null;
        CurrencyId[] keys = null;
        var next = new Object2LongOpenHashMap<CurrencyId>(2);
        var previous = new Object2LongOpenHashMap<CurrencyId>(2);
        // 候选只计算净额，确定路线后才创建不可变报价和预留明细。
        for (int i = 0; i < routes.size(); i++) {
            var plan = routes.get(i);
            next.clear();
            if (!routeValid(context, plan, product, usage, cost, next)) continue;
            // 只有相同币种集合才能替换首个有效方案，整轮复用这组键。
            if (keys == null) keys = next.keySet().toArray(CurrencyId[]::new);
            else if (!better(keys, next, previous)) continue;
            best = plan;
            var temp = previous;
            previous = next;
            next = temp;
        }
        if (best == null) throw new StaleOffer(query.key());
        return price(best, MoneyMath128.BPS_ONE);
    }

    private boolean routeValid(ExecutionContext context, Plan plan, ShopCatalog.Product product, Usage usage,
                               @Nullable Map<CurrencyId, Long> cost, Object2LongOpenHashMap<CurrencyId> next) {
        return plan.allows(context, query.buy(), query.count())
                && available(plan, query.count())
                && candidate(plan, product, usage, next)
                && (cost == null || !ShopCatalog.spreadInverted(next, cost));
    }

    private @Nullable Map<CurrencyId, Long> oppositeAmounts(ExecutionContext context) {
        var opposite = new Query(query.operation(), query.player(), query.key(),
                query.buy() ? Side.SELL : Side.BUY, query.count(), query.now(), query.online(), query.stage());
        var state = new Snapshot(snapshot.stocks(), snapshot.buys(), snapshot.sales(), null, snapshot.expires());
        try {
            return new CompositePoolQuoter(catalog, currencies, opposite, state).select(context, false).quote().amounts();
        } catch (StaleOffer unavailable) {
            return null;
        }
    }

    private boolean candidate(Plan plan, ShopCatalog.Product product, Usage usage,
                              Object2LongOpenHashMap<CurrencyId> amounts) {
        try {
            values(plan, amounts, null);
            adjust(product, amounts, MoneyMath128.BPS_ONE, usage, null);
            return true;
        } catch (StaleOffer unavailable) {
            // 剩余物抵扣后无正收益的路线不能使其他独立配方失效。
            return false;
        }
    }

    /** 异币和彼此不占优的价格保留配置优先级，不将不同精度的最小货币单位相加。 */
    private boolean better(CurrencyId[] keys, Object2LongOpenHashMap<CurrencyId> next,
                           Object2LongOpenHashMap<CurrencyId> previous) {
        if (next.size() != keys.length) return false;
        boolean wins = false;
        for (var key : keys) {
            long amount = next.getLong(key);
            if (amount == 0) return false;
            int cmp = Long.compare(amount, previous.getLong(key));
            if (query.buy()) cmp = -cmp;
            if (cmp < 0) return false;
            wins |= cmp > 0;
        }
        return wins;
    }

    private boolean available(Plan plan, int count) {
        for (var ingredient : plan.ingredients()) {
            var source = Objects.requireNonNull(catalog.products().get(ingredient.key()).source());
            var stock = snapshot.stocks().get(source.pool());
            long units = ingredient.units(count);
            if (query.buy() ? stock.available() - source.model().curve().minimum() < units
                    : Long.MAX_VALUE - stock.available() - stock.held() < units) return false;
        }
        for (var term : plan.adjustments()) {
            if (query.buy() != term.wear()) continue;
            var part = term.item();
            var source = Objects.requireNonNull(catalog.products().get(part.key()).source());
            var stock = snapshot.stocks().get(source.pool());
            long needed = term.wear() ? 1 : part.units(count);
            if (stock.available() - source.model().curve().minimum() < needed) return false;
        }
        return true;
    }

    Offer price(Plan plan, int factor) {
        var product = catalog.products().get(query.key());
        var policy = product.policy();
        var moves = new ArrayList<Move>();
        var amounts = new Object2LongOpenHashMap<CurrencyId>();
        long expires = values(plan, amounts, moves);
        var usage = query.buy() ? snapshot.buys() : snapshot.sales();
        long maximum = policy == null ? Long.MAX_VALUE : policy.maximum(query.buy(), query.stage());
        if (query.count() > maximum - usage.count()) throw new StaleOffer("quota");
        var taxes = product.taxPpm() == 0 ? null : new Object2LongOpenHashMap<CurrencyId>(amounts.size());
        long gross = adjust(product, amounts, factor, usage, taxes);
        var opposite = query.buy() ? snapshot.sales() : snapshot.buys();
        List<Stock> references = plan.adjustments().isEmpty() ? List.of() : plan.adjustments().stream().map(a -> catalog.products().get(a.item().key()).source())
                .map(source -> snapshot.stocks().get(source.pool())).distinct().toList();
        var personal = new Limit(usage, opposite, maximum, gross);
        var contract = snapshot.contract();
        if (contract != null) contract.check(query.count());
        var constraints = contract == null ? List.of(personal) : List.of(personal, contract);
        var resources = new MarketResources(moves, references, constraints, expires);
        var quote = new MarketQuote(query.operation(), query.player(), query.key(), query.side(), query.count(),
                query.buy() ? product.funding() : FundingMode.ROUTED, amounts, catalog.epoch(), plan.id());
        return new Offer(quote, resources, plan, taxes == null ? Map.of() : it.unimi.dsi.fastutil.objects.Object2LongMaps.unmodifiable(taxes));
    }

    private long values(Plan plan, Object2LongOpenHashMap<CurrencyId> amounts, @Nullable List<Move> moves) {
        long expires = snapshot.expires();
        for (var input : plan.ingredients()) {
            var atom = Objects.requireNonNull(catalog.products().get(input.key()).source());
            var stock = snapshot.stocks().get(atom.pool());
            long units = input.units(query.count());
            if (moves != null) moves.add(new Move(stock, units, stock.pricingOffset(atom, query.now()),
                    Math.max(query.now(), stock.sampled())));
            evaluate(atom, stock, units, amounts, query.buy());
            expires = Math.min(expires, atom.model().curve().expires(query.now()));
        }
        return Math.min(expires, adjustments(plan, amounts));
    }

    private long adjustments(Plan plan, Object2LongOpenHashMap<CurrencyId> amounts) {
        if (plan.adjustments().isEmpty()) return Long.MAX_VALUE;
        var credits = new Object2LongOpenHashMap<CurrencyId>();
        long end = Long.MAX_VALUE;
        for (var term : plan.adjustments()) {
            if (term.wear() && !query.buy()) continue;
            var part = term.item();
            var source = Objects.requireNonNull(catalog.products().get(part.key()).source());
            var stock = snapshot.stocks().get(source.pool());
            end = Math.min(end, source.model().curve().expires(query.now()));
            boolean buy = term.wear() || !query.buy();
            long units = Math.multiplyExact(part.numerator(), query.count());
            var adjustment = new Object2LongOpenHashMap<CurrencyId>();
            evaluate(source, stock, term.wear() ? 1 : part.units(query.count()), adjustment, buy);
            for (var entry : adjustment.object2LongEntrySet()) {
                long value = entry.getLongValue();
                var id = entry.getKey();
                if (term.wear()) {
                    long wear = MoneyMath128.multiplyDiv(value, units, part.denominator(), MoneyMath128.Rounding.CEIL);
                    amounts.put(id, Math.addExact(amounts.getLong(id), wear));
                } else credits.put(id, Math.addExact(credits.getLong(id), value));
            }
        }
        subtractCredits(amounts, credits);
        return end;
    }

    private void subtractCredits(Object2LongOpenHashMap<CurrencyId> amounts, Object2LongOpenHashMap<CurrencyId> credits) {
        for (var entry : credits.object2LongEntrySet()) {
            var id = entry.getKey();
            long total = amounts.getLong(id);
            long floor = query.buy() ? MoneyMath128.multiplyBps(total, 500, MoneyMath128.Rounding.CEIL) : 0;
            long remaining = total - entry.getLongValue();
            if (!query.buy() && remaining <= 0) throw new StaleOffer(query.key());
            if (total > 0) amounts.put(id, Math.max(remaining, floor));
        }
    }

    private void evaluate(ShopCatalog.Source atom, Stock stock, long units, Object2LongOpenHashMap<CurrencyId> amounts, boolean buy) {
        var frame = new PricingCurve.Frame(atom.model().median(), query.now(), query.online(),
                query.stage() == null ? -1 : query.stage(), snapshot.buys().count(), snapshot.sales().count(),
                stock.bought(), stock.sold());
        var prices = buy ? atom.buy() : atom.sell();
        for (var entry : prices.entrySet()) {
            var spec = Objects.requireNonNull(currencies.find(entry.getKey()));
            var id = spec.id();
            long price = atom.model().price(entry.getValue(), spec.scale(), stock.available(), units, buy, frame,
                    stock.pricingOffset(atom, query.now()));
            amounts.put(id, Math.addExact(amounts.getLong(id), price));
        }
    }

    private long adjust(ShopCatalog.Product product, Object2LongOpenHashMap<CurrencyId> amounts, int factor,
                        Usage usage, @Nullable Object2LongOpenHashMap<CurrencyId> taxes) {
        var policy = product.policy();
        if (!query.buy() && snapshot.contract() != null && policy != null && policy.bonusBps() > 0) {
            amounts.replaceAll((id, value) -> MoneyMath128.multiplyBps(value, MoneyMath128.BPS_ONE + policy.bonusBps(),
                    MoneyMath128.Rounding.FLOOR));
        }
        var tiers = query.buy() || policy == null ? null : policy.schedule();
        long gross = tiers == null ? 0 : distribute(amounts, usage, tiers, factor);
        int scale = tiers == null ? factor : MoneyMath128.BPS_ONE;
        var iterator = amounts.object2LongEntrySet().fastIterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            var price = TradePrice.calculate(entry.getLongValue(), scale, product.taxPpm(), query.buy());
            if (taxes != null && price.tax() > 0) taxes.put(entry.getKey(), price.tax());
            entry.setValue(price.net());
        }
        return gross;
    }

    private static long distribute(Object2LongOpenHashMap<CurrencyId> amounts, Usage usage,
                                   com.aether.shop.domain.ProgressiveSellSchedule tiers, int factor) {
        amounts.replaceAll((id, price) -> TradePrice.calculate(price, factor, 0, false).gross());
        var primary = CurrencyId.of(tiers.primary());
        long gross = amounts.removeLong(primary);
        long kept = tiers.apply(usage.gross(), gross, (code, value) -> {
            var id = CurrencyId.of(code);
            amounts.put(id, Math.addExact(amounts.getLong(id), value));
        });
        if (kept != 0) amounts.put(primary, kept);
        return gross;
    }
}
