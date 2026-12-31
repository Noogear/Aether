package com.aether.sky.addon.oneblock.storage;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static org.junit.jupiter.api.Assertions.*;

public final class OneBlockLedgerTest {
    public static final class Fixture implements AutoCloseable {
        public final BackgroundIoExecutor io = new BackgroundIoExecutor("oneblock-ledger", 3);
        public final SessionRegistry sessions = SessionRegistry.forStandalone();
        public final DatabasePool pool;
        public final UUID first = new UUID(10, 42);
        public final UUID second = new UUID(11, 42);
        public final OneBlockProgressStore store;
        public OneBlockPack rules;

        public Fixture(Path dir) { this(dir, OneBlockExamples.FULL); }

        public Fixture(Path dir, OneBlockPack initial) {
            rules = initial;
            pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("career.db"), "career"), io);
            pool.writeTransactionVoid(sql -> {
                sql.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)");
                sql.update("INSERT INTO sky_islands(id) VALUES(?)", q -> q.setString(1, first.toString()));
                sql.update("INSERT INTO sky_islands(id) VALUES(?)", q -> q.setString(1, second.toString()));
            });
            store = new OneBlockProgressStore(pool, x -> x, () -> rules, io, sessions, ignored -> {});
        }

        public OneBlockRun join(UUID island, UUID id) {
            var session = sessions.attachSynthetic(id, UUID.randomUUID());
            store.preloadSessionAsync(session).orTimeout(5, TimeUnit.SECONDS).join();
            return store.acquire(island, id);
        }

        public boolean act(OneBlockRun run, Action action, int count, long value) {
            return store.decide(run, new Choice(action, count, value, OVERWORLD)).orTimeout(5, TimeUnit.SECONDS).join();
        }

        @Override public void close() {
            store.close();
            sessions.close();
            pool.close();
            io.close();
        }
    }

    @Test
    public void worldContainersAreIndependentAndRebirthSurvivesDeletingTheIsland(@TempDir Path dir) {
        try (Fixture f = new Fixture(dir)) {
            UUID player = UUID.randomUUID();
            var run = f.join(f.first, player);
            var a = run.anchor(OVERWORLD);
            for (int k = 0; k < 1600; k++) {
                a.advanceStage();
                f.store.markDirty(a);
            }
            run.anchor(NETHER).advanceStage();
            run.anchor(NETHER).updateContainerState(1, new byte[]{4, 5});
            a.updateContainerState(1600, new byte[]{2, 3});
            f.store.markDirty(a);
            f.sessions.detachPlayer(player);
            run = f.join(f.first, player);
            assertArrayEquals(new byte[]{2, 3}, run.anchor(OVERWORLD).containerBlob());
            assertArrayEquals(new byte[]{4, 5}, run.anchor(NETHER).containerBlob());
            assertFalse(f.act(run, Action.REBIRTH, 1, 0));
            run.anchor(OVERWORLD).updateContainerState(1600, new byte[0]);
            run.anchor(NETHER).updateContainerState(1, new byte[0]);
            assertTrue(f.act(run, Action.CLAIM, 0, 0));
            assertFalse(f.act(run, Action.CLAIM, 0, 0));
            assertTrue(f.act(run, Action.REBIRTH, 1, 0));
            assertEquals(0, run.anchor(OVERWORLD).minedCount());
            long coins = run.game.get(COINS);
            long star = run.game.value("event.star__star");
            assertTrue(star > 0 && coins > 0);
            f.sessions.detachPlayer(player);
            f.pool.writeTransactionVoid(sql -> sql.update("DELETE FROM sky_islands WHERE id=?",
                    q -> q.setString(1, f.first.toString())));
            run = f.join(f.second, player);
            assertEquals(1, run.game.rank());
            assertEquals(star, run.game.value("event.star__star"));
            assertEquals(coins, run.game.get(COINS));
            assertFalse(f.act(run, Action.CLAIM, 0, 0));
            assertEquals(0, run.game.get(PROGRESS));
        }
    }

    @Test
    public void pendingBatchSurvivesPurgeAndDoesNotRecreateResetProgress(@TempDir Path dir) {
        try (Fixture f = new Fixture(dir)) {
            UUID a = UUID.randomUUID();
            UUID b = UUID.randomUUID();
            var purged = f.join(f.first, a);
            var reset = f.join(f.second, b);
            var other = f.store.acquire(f.second, a);
            for (var run : java.util.List.of(purged, reset, other)) {
                run.anchor(OVERWORLD).advanceStage();
                f.store.markDirty(run.anchor(OVERWORLD));
            }
            f.pool.writeTransactionVoid(sql -> sql.update("DELETE FROM sky_islands WHERE id=?",
                    q -> q.setString(1, f.first.toString())));
            f.pool.writeTransactionVoid(sql -> f.store.resetIslandInTransaction(sql, f.second));
            f.store.evictIslandFromSessions(f.second);
            f.sessions.detachPlayer(a);
            f.sessions.detachPlayer(b);
            var next = f.join(f.second, a);
            assertEquals(2, next.game.get(LIFETIME));
            assertEquals(0, next.game.get(OW));
            assertEquals(1, f.join(f.second, b).game.get(LIFETIME));
            assertNull(f.store.find(f.first, a));
            assertEquals(1, f.store.totalSqlBatches());
        }
    }

    @Test
    public void closingMarketBlocksNewTradesButPreservesCancellationAndCollection(@TempDir Path dir) {
        try (Fixture f = new Fixture(dir)) {
            var seller = f.join(f.first, UUID.randomUUID());
            var buyer = f.join(f.second, UUID.randomUUID());
            seller.game.write(seller.game.rules.symbols.slot("asset.default__0_ticket"), 3);
            buyer.game.set(COINS, 1000);
            assertTrue(f.act(seller, Action.SELL, 3, 500));
            long first = f.store.listings(0, seller.game.player).join().getFirst().id();
            assertTrue(f.act(buyer, Action.BUY, 500, first));
            assertTrue(f.act(seller, Action.SELL, 3, 500));
            long second = f.store.listings(0, seller.game.player).join().getFirst().id();
            f.rules = OneBlockExamples.LOOP;
            assertFalse(f.act(buyer, Action.BUY, 500, second));
            assertSame(seller, f.store.acquire(f.first, seller.game.player));
            assertSame(buyer, f.store.acquire(f.second, buyer.game.player));
            assertFalse(f.act(seller, Action.SELL, 3, 500));
            assertFalse(f.act(buyer, Action.BUY, 500, second));
            assertTrue(f.store.listings(0, buyer.game.player).join().isEmpty());
            assertEquals(second, f.store.listings(0, seller.game.player).join().getFirst().id());
            assertTrue(f.act(seller, Action.CANCEL, 0, second));
            assertTrue(f.act(seller, Action.COLLECT, 0, 0));
            assertEquals(2, seller.game.value("asset.default__0_ticket"));
            assertEquals(500, seller.game.get(COINS));
            assertEquals(500, buyer.game.get(COINS));
            assertTrue(f.store.listings(0, seller.game.player).join().isEmpty());
        }
    }

    @Test
    public void oneLotTwoBuyersAndOfflineSeller(@TempDir Path dir) {
        try (Fixture f = new Fixture(dir)) {
            UUID seller = UUID.randomUUID();
            var source = f.join(f.first, seller);
            var a = f.join(f.second, UUID.randomUUID());
            var b = f.join(f.second, UUID.randomUUID());
            source.game.write(source.game.rules.symbols.slot("asset.default__0_ticket"), 1);
            source.game.write(source.game.rules.symbols.slot("asset.default__0_portal_frame_bound"), 1);
            a.game.set(COINS, 1000);
            b.game.set(COINS, 1000);
            assertFalse(f.act(source, Action.SELL, 1, 500));
            assertTrue(f.act(source, Action.SELL, 3, 500));
            assertEquals(0, source.game.value("asset.default__0_ticket"));
            f.sessions.detachPlayer(seller);
            long id = f.store.listings(0, seller).join().getFirst().id();
            assertFalse(f.act(a, Action.BUY, 499, id));
            Choice buy = new Choice(Action.BUY, 500, id, OVERWORLD);
            CompletableFuture<Boolean> x = f.store.decide(a, buy);
            CompletableFuture<Boolean> y = f.store.decide(b, buy);
            assertNotEquals(x.join(), y.join());
            assertTrue(f.store.listings(0, seller).join().isEmpty());
            source = f.join(f.first, seller);
            assertTrue(f.act(source, Action.COLLECT, 0, 0));
            assertFalse(f.act(source, Action.COLLECT, 0, 0));
            assertEquals(1, a.game.value("asset.default__0_ticket") + b.game.value("asset.default__0_ticket"));
            assertEquals(2000, a.game.get(COINS) + b.game.get(COINS) + source.game.get(COINS));
            assertEquals(1, source.game.value("asset.default__0_portal_frame_bound"));
        }
    }

    @Test
    public void portalRequiresRankAndEscrowAndFailedDepositDoesNotConsumeFunds(@TempDir Path dir) {
        try (Fixture f = new Fixture(dir)) {
            var one = f.join(f.first, UUID.randomUUID());
            var two = f.join(f.first, UUID.randomUUID());
            one.game.write(one.game.rules.symbols.slot("asset.default__0_portal_frame_bound"), 40);
            two.game.write(two.game.rules.symbols.slot("asset.default__0_portal_frame_tradable"), 9);
            assertFalse(f.act(one, Action.CONTRIBUTE, 40, 0));
            assertEquals(40, one.game.value("asset.default__0_portal_frame_bound"));
            for (int rank = 0; rank < 2; rank++) {
                one.game.set(OW, one.game.required());
                one.game.set(PROGRESS, one.game.required());
                assertTrue(f.act(one, Action.REBIRTH, 1, 0));
            }
            assertTrue(f.act(one, Action.CONTRIBUTE, 40, 0));
            assertFalse(f.act(two, Action.OPEN, 0, 0));
            assertFalse(f.act(two, Action.CONTRIBUTE, 9, 0));
            assertEquals(9, two.game.value("asset.default__0_portal_frame_tradable"));
            assertTrue(f.act(two, Action.CONTRIBUTE, 8, 0));
            assertTrue(f.act(one, Action.OPEN, 0, 0));
            assertFalse(f.act(one, Action.OPEN, 0, 0));
            assertTrue(f.store.ledger.gate(f.first, f.rules).open());
            assertFalse(f.store.ledger.gate(f.second, f.rules).open());
        }
    }

    @Test
    public void withdrawalSurvivesReconnectAndCannotBeAcknowledgedTwice(@TempDir Path dir) {
        try (Fixture f = new Fixture(dir)) {
            UUID player = UUID.randomUUID();
            var run = f.join(f.first, player);
            run.game.income(1500);
            assertTrue(f.act(run, Action.WITHDRAW, 0, 1100));
            f.sessions.detachPlayer(player);
            run = f.join(f.first, player);
            assertEquals(400, run.game.get(COINS));
            assertEquals(1100, run.game.get(PAYOUT));
            assertFalse(f.act(run, Action.WITHDRAW, 0, 1));
            assertFalse(f.act(run, Action.PAID, 0, 2));
            assertTrue(f.act(run, Action.PAID, 0, 1));
            assertFalse(f.act(run, Action.PAID, 0, 1));
            assertEquals(1100, run.game.get(EXPORTED));
        }
    }

    @Test
    public void realSessionPathMinesThroughGateAndResumesPaidTrial(@TempDir Path dir) {
        try (Fixture f = new Fixture(dir)) {
            UUID id = new UUID(20, 42);
            OneBlockRun run = f.join(f.first, id);
            for (int rank = 0; rank <= 6; rank++) {
                assertEquals(rank, run.game.rank());
                var ow = run.anchor(OVERWORLD);
                var ne = run.anchor(NETHER);
                while (run.game.get(OW) < run.game.overworld()) mine(f, ow);
                while (run.game.get(NE) < run.game.nether()) mine(f, ne);
                while (!run.game.ready()) mine(f, ow);
                if (rank == 6) {
                    assertTrue(f.act(run, Action.CONTRIBUTE, 48, 0));
                    assertTrue(f.act(run, Action.OPEN, 0, 0));
                }
                assertTrue(f.act(run, Action.REBIRTH, 1, 0));
                f.sessions.detachPlayer(id);
                run = f.join(f.first, id);
                assertEquals(0, run.game.get(PROGRESS));
            }
            assertTrue(f.store.ledger.gate(f.first, f.rules).open());
            assertTrue(f.store.decide(run, new Choice(Action.CHALLENGE, 1, 0, END, "realms__vault")).join());
            for (int i = 0; i < 96; i++) mine(f, run.anchor(END));
            assertFalse(run.game.mineable(END));
            long tickets = run.game.value("asset.default__0_ticket");
            assertTrue(f.store.decide(run, new Choice(Action.CHALLENGE, 1, 0, END, "dungeons__ruin")).join());
            assertTrue(f.store.decide(run, new Choice(Action.WAVE, 1, 0, END)).join());
            f.sessions.detachPlayer(id);
            run = f.join(f.first, id);
            assertEquals(2, run.game.get(WAVE));
            assertFalse(f.store.decide(run, new Choice(Action.WAVE, 1, 0, END)).join());
            assertTrue(f.store.decide(run, new Choice(Action.WAVE, 2, 0, END)).join());
            assertTrue(f.store.decide(run, new Choice(Action.WAVE, 3, 0, END)).join());
            assertFalse(f.store.decide(run, new Choice(Action.WAVE, 3, 0, END)).join());
            assertEquals(tickets - 1, run.game.value("asset.default__0_ticket"));
            assertEquals(96, run.anchor(END).minedCount());
            assertEquals(2, run.game.get(CLEARS));
            assertEquals(28, run.game.value("asset.default__0_stardust"));
            assertTrue(f.store.totalSqlRows() < run.game.get(LIFETIME) / 8);
        }
    }

    private static void mine(Fixture f, OneBlockLiveProgress live) {
        live.advanceStage();
        f.store.markDirty(live);
    }
}
