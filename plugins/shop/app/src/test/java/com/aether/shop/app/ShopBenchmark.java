package com.aether.shop.app;

import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.execution.ExecutionContext;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopEscrow.Account;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** 用生产报价器、预留入口与 SQLite 翻页读路径测量业务开销。 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class ShopBenchmark {
    private final ResourceReservationManager reservations = new ResourceReservationManager(() -> 1500);
    private final List<String> keys = List.of("pool:iron", "pool:stone", "contract:current");
    private final ExecutionContext context = ExecutionContext.create();
    private BackgroundIoExecutor io;
    private DatabasePool database;
    private OrderJournal orders;
    private CompositePoolQuoter pricing;
    private Path file;

    @Setup public void setup() throws IOException {
        file = Files.createTempFile("shop-jmh", ".db");
        io = new BackgroundIoExecutor("shop-jmh", 2);
        database = new DatabasePool(DatabaseConfig.sqlite(file, "shop"), io);
        orders = new OrderJournal(database, new ShopDatabase(database).migrate());
        database.writeTransactionVoid(s -> {
            for (int i = 0; i < 10_000; i++) {
                int row = i;
                s.update("""
                        INSERT INTO shop_orders(id,market,owner,sample,coin,price,buyout,quantity,tax,version,expires,
                          remaining,reserved,bidder,status,pending,created,retry_ms,keywords)
                        VALUES (?,'escrow_buyorder',?,?,'coins',?,0,1,0,1,?,1,?,NULL,'OPEN',NULL,?,0,'stone minecraft:stone stone')
                        """, p -> p.setString(1, UUID.randomUUID().toString()).setString(2, UUID.randomUUID().toString())
                        .setString(3, "sample" + row % 100).setInt(4, row + 1).setLong(5, Long.MAX_VALUE)
                        .setInt(6, row + 1).setInt(7, row));
            }
        });
        pricing = pricing();
        if (orders.page(Account.BUY_ORDER, null, ShopSearch.Query.ALL, 9000, 45).join().rows().size() != 45
                || orders.page(Account.BUY_ORDER, null, new ShopSearch.Query("石头", List.of("stone")), 9000, 45).join().total() != 10_000
                || pricing.catalog().plans().get("product").size() != 256) throw new AssertionError("Invalid workload");
    }

    private CompositePoolQuoter pricing() {
        var currencies = new CurrencyRegistry(List.of(ShopFixture.spec(com.aether.gameplay.economy.CurrencyId.COINS, true)));
        var input = new StringBuilder();
        var names = IntStream.range(0, 16).mapToObj(i -> "item" + i).toList();
        for (String key : names) input.append(key).append("""
                :
                  item: STONE
                  pool: %s
                  initial-stock: 100000
                  funding: WALLET_ONLY
                  buy: {coins: 100}
                  sell: {coins: 90}
                  tax-ppm: 0
                """.formatted(key));
        input.append("""
                product:
                  item: STONE_BUTTON
                  funding: WALLET_ONLY
                  tax-ppm: 1000
                  recipes:
                    - id: test
                      yield: 1
                      safe-sell: true
                      inputs:
                        - {any-of: %s, count: 1}
                        - {any-of: %s, count: 1}
                """.formatted(names, names));
        var catalog = ShopCatalog.codec(currencies).decodeOrThrow(YamlLoader.parseString(input.toString()));
        var query = new CompositePoolQuoter.Query(UUID.randomUUID(), UUID.randomUUID(), "product", Side.BUY, 1, 1, 50, null);
        return database.read(s -> CompositePoolQuoter.load(s, catalog, currencies, query));
    }

    @Benchmark public Object quote256() { return pricing.select(context); }

    @Benchmark @Threads(4) public boolean reserveShared() {
        return reservations.submit(keys, () -> CompletableFuture.completedFuture(true)).isCompletedExceptionally();
    }

    @Benchmark public Object page10000() { return orders.page(Account.BUY_ORDER, null, ShopSearch.Query.ALL, 9000, 45).join().rows(); }

    @Benchmark public Object search10000() {
        return orders.page(Account.BUY_ORDER, null, new ShopSearch.Query("石头", List.of("stone")), 9000, 45).join();
    }

    @Benchmark public Object match10000() { return orders.best(pricing.query().player(), "sample23",
            com.aether.gameplay.economy.CurrencyId.COINS).join(); }

    @TearDown public void close() throws IOException {
        database.close();
        io.close();
        Files.delete(file);
    }
}
