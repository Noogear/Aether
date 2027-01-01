package com.aether.shop.addon.playershop;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.spatial.PackedPos;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.shop.api.RegionLiquidationCoordinator;
import com.aether.shop.api.RegionLiquidationCoordinator.Change;
import com.aether.shop.api.RegionLiquidationCoordinator.Kind;
import com.aether.shop.api.ShopStorage;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class BoxStoreTest {
    private static final int UNLIMITED = Integer.MAX_VALUE;
    private final UUID island = UUID.randomUUID(), owner = UUID.randomUUID(), newOwner = UUID.randomUUID();
    private final UUID tenant = UUID.randomUUID();
    private final Box box = new Box(UUID.randomUUID(), owner, island,
            new Box.Address(UUID.randomUUID(), PackedPos.packBlock(15, 72, 0), PackedPos.packBlock(16, 72, 0), "CHEST"),
            new Box.Terms("stone", CurrencyId.COINS, 50, 20, false), 1);

    private static ShopStorage storageStub(ItemTransferLedger items) {
        return new ShopStorage() {
            @Override public ResourceScope.Registration bind(RegionLiquidationCoordinator coordinator) { return () -> {}; }
            @Override public ItemTransferLedger custody() { return items; }
            @Override public CompletableFuture<Exchange> ready() { return CompletableFuture.failedFuture(new UnsupportedOperationException()); }
            @Override public boolean canTrade(Player player) { return true; }
            @Override public CompletableFuture<DatabasePool.Page<Sale>> boxHistory(UUID b, UUID o, int off, int lim) {
                return CompletableFuture.completedFuture(new DatabasePool.Page<>(List.of(), 0));
            }
            @Override public void recordLiquidationCheck(SqlSession s, UUID ticket, UUID boxId, UUID op) {}
            @Override public Region region(UUID o, UUID w, int x, int z) { return new Region(null, true); }
            @Override public CompletableFuture<@Nullable Boolean> committed(UUID i, UUID op) { return CompletableFuture.completedFuture(null); }
        };
    }

    private Change change(Kind kind) {
        return new Change(UUID.randomUUID(), island, kind, owner, kind == Kind.TRANSFER ? newOwner : null, tenant::equals);
    }

    @Test void transferProjectsTrustAndDestructiveMutationsAlwaysDrain() {
        assertNull(change(Kind.LIQUIDATE).nextOwner(owner));
        assertNull(change(Kind.LIQUIDATE).nextOwner(tenant));
        assertEquals(owner, change(Kind.KEEP).nextOwner(owner));
        assertEquals(newOwner, change(Kind.TRANSFER).nextOwner(owner));
        assertEquals(tenant, change(Kind.TRANSFER).nextOwner(tenant));
        assertNull(change(Kind.TRANSFER).nextOwner(UUID.randomUUID()));
    }

    @Test void expansionAdvancesVersionAndReservesBothColumns(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("expand", 1);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("shop.db"), "shop"), io)) {
            var store = new BoxStore(db, storageStub(new ItemTransferLedger(db, "shop_items")));
            store.migrate().join();
            var a = box.address();
            var single = new Box(box.id(), owner, island, new Box.Address(a.world(), a.other(), a.other(), a.type()),
                    box.terms(), 1);
            store.create(single, UNLIMITED, UNLIMITED).join();
            assertTrue(store.active(single).join());
            assertThrows(IllegalArgumentException.class, () -> single.expand(PackedPos.packBlock(13, 72, 0)));
            var pair = store.expand(single, a.main()).join();
            assertEquals(a, pair.address());
            assertEquals(2, pair.version());
            assertFalse(store.active(single).join());
            assertEquals(List.of(pair), store.load("", 128).join().stream().filter(s -> s.state().equals("ACTIVE")).map(BoxStore.Saved::box).toList());
            assertThrows(CompletionException.class, () -> store.expand(single, a.main()).join());
            var conflict = new Box(UUID.randomUUID(), owner, island, new Box.Address(a.world(), a.other(),
                    PackedPos.packBlock(17, 72, 0), a.type()), box.terms(), 1);
            assertThrows(CompletionException.class, () -> store.create(conflict, UNLIMITED, UNLIMITED).join());
            assertThrows(CompletionException.class, () -> store.remove(single, single.owner()).join());
            store.remove(pair, pair.owner()).join();
            var actor = store.pool().read(s -> s.queryOne("SELECT actor FROM shop_box_actions WHERE box=? AND action='REMOVE'",
                    p -> p.setString(1, pair.id().toString()), r -> r.getString(1)));
            assertEquals(pair.owner().toString(), actor);
            store.create(conflict, UNLIMITED, UNLIMITED).join();
            assertEquals(List.of(conflict), store.load("", 128).join().stream().map(BoxStore.Saved::box).toList());
        }
    }

    @Test void neitherSideClaimableBeforeCommitAndTombstonesCoverBothHalves(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("box", 1);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("box.db"), "shop"), io)) {
            var items = new ItemTransferLedger(db, "shop_items");
            db.writeTransactionVoid(s -> items.schemaDdl().forEach(s::execute));
            var store = new BoxStore(db, storageStub(items));
            store.migrate().join();
            store.create(box, UNLIMITED, UNLIMITED).join();
            var request = change(Kind.LIQUIDATE);
            assertEquals(List.of(box), store.freeze(request).join().stream().map(BoxStore.Pending::box).toList());
            assertFalse(store.active(box).join());
            assertTrue(store.load("", 128).join().stream().filter(s -> s.state().equals("ACTIVE")).map(BoxStore.Saved::box).toList().isEmpty());
            var op = request.operation();
            store.reserve(box, op, List.of(new Box.Slot(0, "1:first"), new Box.Slot(53, "1:second"))).join();
            assertTrue(items.readyForOwner(owner).join().isEmpty());
            var pending = store.pending(op).join().getFirst();
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> store.settle(s, pending, 45)));
            store.drained(box, op).join();
            items.returnHeldOnStartup();
            assertTrue(items.readyForOwner(owner).join().isEmpty());
            var staged = store.pending(op).join().getFirst();
            db.writeTransactionVoid(s -> store.settle(s, staged, 45));
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> store.settle(s, staged, 45)));
            assertEquals(2, items.readyForOwner(owner).join().size());
            assertTrue(store.load("", 128).join().stream().map(BoxStore.Saved::box).toList().isEmpty());
            assertEquals(2, (int) db.read(s -> s.queryOne("SELECT COUNT(*) FROM shop_tombstones WHERE settled=45",
                    p -> {}, r -> r.getInt(1))));
            assertTrue(store.freeze(change(Kind.LIQUIDATE)).join().isEmpty());
        }
    }

    @Test void partialRestoreReopensWholeIslandOnceAcrossRestart(@TempDir Path dir) {
        resume(dir.resolve("rollback.db"), false);
        resume(dir.resolve("settle.db"), true);
    }

    private void resume(Path file, boolean commit) {
        var path = DatabaseConfig.sqlite(file, "shop");
        var second = new Box(UUID.randomUUID(), tenant, island, new Box.Address(box.address().world(), 42, 42, "CHEST"),
                box.terms(), 1);
        var change = change(Kind.TRANSFER);
        try (var io = new BackgroundIoExecutor("initial", 1); var db = new DatabasePool(path, io)) {
            var store = new BoxStore(db, storageStub(new ItemTransferLedger(db, "shop_items")));
            store.migrate().join();
            store.create(box, UNLIMITED, UNLIMITED).join();
            store.create(second, UNLIMITED, UNLIMITED).join();
            var first = store.load("", 1).join().getFirst().box();
            assertNotEquals(first, store.load(first.id().toString(), 1).join().getFirst().box());
            var pending = store.freeze(change).join();
            var a = pending.stream().filter(row -> row.box().equals(box)).findFirst().orElseThrow();
            store.finishRestore(a).join();
            assertThrows(CompletionException.class, () -> store.finishRestore(a).join());
        }
        try (var io = new BackgroundIoExecutor("reopen", 1); var db = new DatabasePool(path, io)) {
            var store = new BoxStore(db, storageStub(new ItemTransferLedger(db, "shop_items")));
            var gate = new ShopGate();
            var op = store.frozen().join().getFirst().operation();
            gate.freeze(island, op);
            assertTrue(gate.blocked(box));
            var pending = store.pending(op).join();
            assertEquals(1, pending.size());
            if (commit) db.writeTransactionVoid(s -> store.settle(s, pending.getFirst(), 1));
            else store.finishRestore(pending.getFirst()).join();
            assertTrue(store.frozen().join().isEmpty());
            var active = store.activeOn(island).join();
            var published = new ArrayList<Box>();
            gate.release(island, op, active, published::add);
            gate.release(island, op, active, published::add);
            assertFalse(gate.blocked(box));
            assertTrue(published.contains(box));
            assertEquals(2, published.size());
            assertTrue(published.stream().anyMatch(b -> b.id().equals(second.id()) && b.version() == (commit ? 2 : 1)));
        }
    }

    @Test void newBindingRollsBackOnlyAcquiredHalvesOnSynchronousAsyncAndSqlFailures() {
        var row = new BoxStore.Saved(box, "ACTIVE", null, null);
        for (var fault : List.of("first", "second", "ready", "sql", "ok")) {
            var acquired = new ArrayList<String>();
            var saved = new AtomicInteger();
            var discarded = new AtomicInteger();
            var work = BoxIndex.create(row, pos -> {
                var part = acquired.isEmpty() ? "first" : "second";
                if (fault.equals(part)) throw new IllegalStateException("occupied");
                acquired.add(part);
                return fault.equals("ready") ? CompletableFuture.failedFuture(new IllegalStateException())
                        : CompletableFuture.completedFuture(null);
            }, () -> {
                saved.incrementAndGet();
                assertEquals(List.of("first", "second"), acquired);
                return fault.equals("sql") ? CompletableFuture.failedFuture(new IllegalStateException())
                        : CompletableFuture.completedFuture(null);
            }, () -> {
                discarded.incrementAndGet();
                assertEquals(switch (fault) { case "first" -> 0; case "second" -> 1; default -> 2; }, acquired.size());
                acquired.clear();
                return CompletableFuture.completedFuture(null);
            });
            if (fault.equals("ok")) work.join();
            else assertThrows(CompletionException.class, work::join);
            assertEquals(fault.equals("ok") ? 0 : 1, discarded.get());
            assertEquals(fault.equals("ok") || fault.equals("sql") ? 1 : 0, saved.get());
            assertEquals(fault.equals("ok") ? 2 : 0, acquired.size());
        }
    }

    @Test void playerAndRegionQuotasEnforceAtomicCaps(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("quota", 1);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("quota.db"), "shop"), io)) {
            var store = new BoxStore(db, storageStub(new ItemTransferLedger(db, "shop_items")));
            store.migrate().join();
            store.create(box, 1, 2).join();
            var second = new Box(UUID.randomUUID(), owner, island,
                    new Box.Address(box.address().world(), PackedPos.packBlock(20, 72, 0), PackedPos.packBlock(20, 72, 0), "CHEST"),
                    box.terms(), 1);
            var playerErr = assertThrows(CompletionException.class, () -> store.create(second, 1, 2).join());
            assertInstanceOf(BoxStore.QuotaExceeded.class, playerErr.getCause());
            assertFalse(((BoxStore.QuotaExceeded) playerErr.getCause()).region);
            var peer = new Box(UUID.randomUUID(), tenant, island,
                    new Box.Address(box.address().world(), PackedPos.packBlock(21, 72, 0), PackedPos.packBlock(21, 72, 0), "CHEST"),
                    box.terms(), 1);
            var regionErr = assertThrows(CompletionException.class, () -> store.create(peer, 5, 1).join());
            assertInstanceOf(BoxStore.QuotaExceeded.class, regionErr.getCause());
            assertTrue(((BoxStore.QuotaExceeded) regionErr.getCause()).region);
        }
    }
}
