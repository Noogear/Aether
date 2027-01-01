package com.aether.shop.app;

import com.aether.core.config.YamlLoader;
import com.aether.core.execution.ExecutionContext;
import com.aether.shop.api.MarketQuote.Side;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

final class ShoppingFlowTest extends ShopFixture {
    @Test void savedTargetsRemainPrivateAndOrderedAcrossRestart() {
        var store = new Favorites(journal.pool());
        var other = UUID.randomUUID();
        var box = UUID.randomUUID().toString();
        assertTrue(store.save(player, "product", "stone", "").join());
        assertFalse(store.save(player, "product", "stone", "").join());
        assertTrue(store.save(player, "market", "", "").join());
        assertTrue(store.save(player, "market", "stone % _ <red>", "").join());
        assertTrue(store.save(player, "box", box, "stone").join());
        assertTrue(store.save(other, "box", box, "stone").join());
        var pins = store.page(player, false, ShopSearch.Query.ALL, 0, 5).join().rows();
        assertEquals(4, pins.size());
        assertEquals(List.of(pins.getLast()), store.page(player, true, new ShopSearch.Query("ton", java.util.List.of()), 0, 5).join().rows());
        assertTrue(store.page(player, true, new ShopSearch.Query("%", java.util.List.of()), 0, 5).join().rows().isEmpty());
        assertFalse(store.change(other, pins.getFirst().id(), 0, false, ShopSearch.Query.ALL).join());
        assertFalse(store.change(player, pins.getFirst().id(), -1, false, ShopSearch.Query.ALL).join());
        assertFalse(store.change(player, pins.getLast().id(), 1, false, ShopSearch.Query.ALL).join());
        assertTrue(store.change(player, pins.get(2).id(), -1, false, ShopSearch.Query.ALL).join());
        assertTrue(store.change(player, pins.getLast().id(), 0, false, ShopSearch.Query.ALL).join());
        restart();
        var reopened = new Favorites(journal.pool());
        assertEquals(List.of(pins.get(2), pins.get(1)), reopened.page(player, false, ShopSearch.Query.ALL, 1, 2).join().rows());
        var saved = reopened.page(other, true, new ShopSearch.Query("stone", java.util.List.of()), 0, 5).join().rows().getFirst();
        assertTrue(reopened.change(other, saved.id(), 0, false, ShopSearch.Query.ALL).join());
        assertFalse(reopened.change(other, saved.id(), 0, false, ShopSearch.Query.ALL).join());
        assertEquals(0, journal.pool().read(s -> s.queryOne("SELECT count(*) FROM shop_favorites WHERE kind='box'",
                p -> {}, r -> r.getInt(1))).intValue());
    }

    @Test void simultaneousSaveCannotDuplicateOrMoveAnExistingShortcut() {
        var store = new Favorites(journal.pool());
        var writes = java.util.stream.IntStream.range(0, 12)
                .mapToObj(i -> store.save(player, "orders", "stone", "")).toList();
        assertEquals(1, writes.stream().map(CompletableFuture::join).filter(Boolean::booleanValue).count());
        assertEquals(1, store.page(player, false, ShopSearch.Query.ALL, 0, 5).join().rows().size());
    }

    @Test void bidChoicesAreUniqueAndCannotOverflowOrExceedBuyout() {
        var steps = it.unimi.dsi.fastutil.ints.IntList.of(1000, 5000);
        assertEquals(List.of(150L, 165L, 225L), ShopDialogs.suggestions(150, 0, steps));
        assertEquals(List.of(150L, 151L), ShopDialogs.suggestions(150, 151, steps));
        assertEquals(List.of(150L), ShopDialogs.suggestions(150, 150, steps));
        assertEquals(List.of(1L, 2L), ShopDialogs.suggestions(1, 0, steps));
        assertEquals(List.of(Long.MAX_VALUE - 1, Long.MAX_VALUE), ShopDialogs.suggestions(Long.MAX_VALUE - 1, 0, steps));
        assertThrows(IllegalArgumentException.class, () -> ShopDialogs.suggestions(4, 3, steps));
    }

    @Test void stockPersonalAllowanceAndHeldItemsBoundTheSameQuoteWithoutTakingAnything() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(YamlLoader.parseString("""
                stone:
                  item: STONE
                  pool: demo
                  initial-stock: 5
                  funding: ROUTED
                  buy: {coins: 120}
                  sell: {coins: 90}
                  tax-ppm: 100000
                  limits:
                    window: {period: daily, zone: UTC}
                    sell: 4
                """));
        var ctx = ExecutionContext.create();
        var buy = load(catalog, Side.BUY);
        assertArrayEquals(new int[]{1,2,3,4,5}, buy.amounts(ctx, 64).stream().toArray());
        var quote = buy.withAmount(2).select(ctx);
        assertEquals(24L, quote.taxes().get(coin));
        assertEquals(264L, quote.quote().amounts().get(coin));
        var sale = load(catalog, Side.SELL);
        assertTrue(sale.amounts(ctx, 0).isEmpty());
        assertEquals(3, sale.amounts(ctx, 3).cardinality());
        assertEquals(4, sale.amounts(ctx, 64).cardinality());
        var full = sale.maximumSale(ctx, 64).select(ctx);
        assertEquals(4, full.quote().quantity());
        assertEquals(36L, full.taxes().get(coin));
        assertEquals(324L, full.quote().amounts().get(coin));
        assertEquals(5, load(catalog, Side.BUY).amounts(ctx, 64).cardinality());
        assertEquals(1000, ledger.balanceMinor(wallet, coin));
    }

    private CompositePoolQuoter load(ShopCatalog catalog, Side side) {
        var q = new CompositePoolQuoter.Query(UUID.randomUUID(), player, "stone", side, 1, System.currentTimeMillis(), 1, null);
        return journal.pool().read(s -> CompositePoolQuoter.load(s, catalog, ledger.currencies(), q));
    }

    @Test void productCompilationUsesTheSharedItemSyntaxAndRejectsAir() {
        var codec = ShopCatalog.codec(ledger.currencies());
        var yaml = "one: { item: '%s', pool: demo, initial-stock: 5, funding: ROUTED, buy: {coins: 120}, sell: {coins: 90}, tax-ppm: 0 }";
        for (String invalid : List.of("bad:", "AIR", "minecraft:cave_air", "minecraft:missing_item", "void_air")) {
            assertThrows(RuntimeException.class, () -> codec.decodeOrThrow(YamlLoader.parseString(yaml.formatted(invalid))), invalid);
        }
        assertEquals("ce:pack:stone", codec.decodeOrThrow(YamlLoader.parseString(yaml.formatted("ce:Pack:Stone")))
                .products().get("one").item());
    }

    @Test void filteredMoveUsesVisibleNeighborsAndStableOwnerScopedAliases() {
        var store = new Favorites(journal.pool());
        var other = UUID.randomUUID();
        var query = new ShopSearch.Query("石头", List.of("stone", "craftengine:demo:stone"));
        store.save(player, "box", "a", "stone minecraft:stone").join();
        store.save(player, "product", "stone", "").join();
        store.save(player, "box", "b", "dirt minecraft:dirt").join();
        store.save(player, "box", "c", "craftengine:demo:stone minecraft:paper").join();
        store.save(other, "box", "a", "other name").join();
        var page = store.page(player, true, query, 0, 1).join();
        assertEquals(2, page.total());
        assertEquals("a", page.rows().getFirst().target());
        assertTrue(store.change(player, page.rows().getFirst().id(), 1, true, query).join());
        assertEquals(List.of("c", "stone", "b", "a"), store.page(player, false, ShopSearch.Query.ALL, 0, 10)
                .join().rows().stream().map(Favorites.Pin::target).toList());
        assertEquals(2, store.page(player, true, query, 90, 1).join().total());
        assertEquals(0, store.page(other, true, query, 0, 10).join().total());
    }

    @Test void priceLabelsFollowTheConnectionLocaleAndExcludeUnknownItems() {
        var labels = java.util.Map.of(java.util.Locale.US, "price", java.util.Locale.SIMPLIFIED_CHINESE, "价格");
        assertEquals("price", MarketDisplay.label(labels, java.util.Locale.UK));
        assertEquals("价格", MarketDisplay.label(labels, java.util.Locale.CHINA));
        assertEquals("价格", MarketDisplay.label(labels, null));
        assertNull(MarketDisplay.label(null, java.util.Locale.US));
    }

    @Test void failedRepeatPreviewStillReachesReceiptWithoutASecondQuote() {
        var errors = new java.util.ArrayList<Throwable>();
        var async = new CompletableFuture<CompositePoolQuoter>();
        var receipt = ShopCheckout.repeatPricing(() -> async, errors::add).thenApply(quote -> quote == null ? "paid" : "repeat");
        async.completeExceptionally(new IllegalStateException("load failed"));
        assertEquals("paid", receipt.join());
        assertNull(ShopCheckout.repeatPricing(() -> { throw new IllegalStateException("scheduler stopped"); }, errors::add).join());
        assertEquals(2, errors.size());
    }

    @Test void spreadGuardClampsExternalEventDiscountsAndBonusesToNoArbitrage() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(YamlLoader.parseString("""
                stone:
                  item: STONE
                  pool: guard_pool
                  initial-stock: 100
                  funding: ROUTED
                  buy: {coins: 100}
                  sell: {coins: 60}
                  tax-ppm: 0
                """));
        var ctx = ExecutionContext.create();
        var buyQuoter = load(catalog, Side.BUY);
        var buyPlan = buyQuoter.select(ctx).plan();
        var discounted = buyQuoter.priceChecked(ctx, buyPlan, 5000);
        assertTrue(discounted.quote().amounts().get(coin) >= 60L);
        var sellQuoter = load(catalog, Side.SELL);
        var sellPlan = sellQuoter.select(ctx).plan();
        var boosted = sellQuoter.priceChecked(ctx, sellPlan, 30000);
        assertTrue(boosted.quote().amounts().get(coin) <= 100L);
        assertEquals(List.of(100L, 105L, 120L),
                ShopDialogs.suggestions(100, 0, it.unimi.dsi.fastutil.ints.IntList.of(500, 2000)));
        assertFalse(ShopCatalog.spreadInverted(java.util.Map.of("coins", 80L), java.util.Map.of("coins", 80L)));
        assertTrue(ShopCatalog.spreadInverted(java.util.Map.of("coins", 81L), java.util.Map.of("coins", 80L)));
        int clampedFactor = SpreadClamp.clamp(f -> java.util.Map.of(coin, 60L * f / 10_000L),
                java.util.Map.of(coin, 100L), false, 30_000);
        assertTrue(60L * clampedFactor / 10_000L <= 100L);
        assertTrue(60L * (clampedFactor + 1) / 10_000L > 100L);
    }

    @Test void reservationQueueWaitsFairlyAndPartialBasketVoidsOnlySkippedSlots() {
        var locks = new ResourceReservationManager(() -> 500);
        var gate = new CompletableFuture<String>();
        var first = locks.submit(List.of("pool:hot"), () -> gate);
        var second = locks.submit(List.of("pool:hot"), () -> CompletableFuture.completedFuture("ok"));
        assertFalse(second.isDone());
        gate.complete("first");
        assertEquals("first", first.join());
        assertEquals("ok", second.join());
        var quickTimeout = new ResourceReservationManager(() -> 30);
        var blocker = new CompletableFuture<Void>();
        var held = quickTimeout.submit(List.of("pool:busy"), () -> blocker);
        var timedOut = quickTimeout.submit(List.of("pool:busy"), () -> CompletableFuture.completedFuture("late"));
        assertThrows(java.util.concurrent.CompletionException.class, timedOut::join);
        blocker.complete(null);
        held.join();
        var basket = new BasketSettlement(shop, player);
        var a = new BasketSettlement.StagedItem(UUID.randomUUID(), "keep");
        var b = new BasketSettlement.StagedItem(UUID.randomUUID(), "skip");
        var kept = basket.acquirePartial(List.of(a, b), () -> {
            var bits = new java.util.BitSet(2);
            bits.set(0);
            return CompletableFuture.completedFuture(bits);
        }).join();
        assertEquals(1, kept.size());
        assertEquals(a, kept.getFirst().stack());
    }

    @Test void worthIndexEstimatesMultiProductBasketAndSparkline() {
        var catalog = ShopCatalog.codec(ledger.currencies()).decodeOrThrow(YamlLoader.parseString("""
                stone:
                  item: STONE
                  pool: est_stone
                  initial-stock: 100
                  funding: ROUTED
                  buy: {coins: 100}
                  sell: {coins: 50}
                  tax-ppm: 0
                iron:
                  item: IRON_INGOT
                  pool: est_iron
                  initial-stock: 100
                  funding: ROUTED
                  buy: {coins: 200}
                  sell: {coins: 100}
                  tax-ppm: 0
                  curve: {type: HYPERBOLIC, median: 50, min: 0.5, max: 2.0}
                """));
        var counts = new it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap<String>();
        counts.put("stone", 10);
        counts.put("iron", 2);
        var estimate = journal.index().estimateSell(catalog, counts, ledger.currencies(), 1);
        assertFalse(estimate.partial());
        assertTrue(estimate.totals().get(coin) > 500L);
        assertEquals(-1, journal.index().priceRatioPercent(catalog, "stone", 1));
        assertEquals(50, journal.index().priceRatioPercent(catalog, "iron", 1));
        assertFalse(journal.index().sparkline(catalog, "iron").isEmpty());
    }
}
