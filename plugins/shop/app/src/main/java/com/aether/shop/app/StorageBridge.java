package com.aether.shop.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.spatial.PackedPos;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.shop.api.RegionLiquidationCoordinator;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopStorage;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/** 数据库迁移可以先于 Sky 就绪。跨区清算不等待开放交易，避免两个恢复流程互相等待。 */
final class StorageBridge implements ShopStorage {
    interface Regions {
        boolean standby();
        Region at(UUID player, UUID world, int x, int z);
        CompletableFuture<@Nullable Boolean> committed(UUID island, UUID operation);
    }

    private record History(UUID world, long position) {}
    record Snapshot(UUID island, Object2LongMap<History> rows) {
        boolean strip(UUID world, int x, int y, int z, long captured) {
            return rows.getOrDefault(new History(world, PackedPos.packBlock(x, y, z)), -1L) >= captured;
        }
    }

    private final CompletableFuture<DatabasePool> database = new CompletableFuture<>();
    private final CompletableFuture<Exchange> access = new CompletableFuture<>();
    private volatile @Nullable RegionLiquidationCoordinator participant;
    private volatile @Nullable Regions regions;
    private volatile @Nullable ItemTransferLedger items;
    private volatile BooleanSupplier adminCreative = () -> false;

    void attachDatabase(DatabasePool pool, ItemTransferLedger ledger) {
        items = ledger;
        database.complete(pool);
    }

    void failDatabase(Throwable error) { database.completeExceptionally(error); }

    void attachExchange(Exchange exchange) { access.complete(exchange); }

    void failExchange(Throwable error) { access.completeExceptionally(error); }

    void attachRegions(@Nullable Regions next) { regions = next; }

    void attachPolicy(BooleanSupplier allowAdminCreative) { adminCreative = allowAdminCreative; }

    @Nullable RegionLiquidationCoordinator coordinator() { return participant; }

    @Nullable Regions regions() { return regions; }

    @Override public synchronized Registration bind(RegionLiquidationCoordinator coordinator) {
        if (participant != null) throw new IllegalStateException("Duplicate container market");
        participant = coordinator;
        return () -> {
            synchronized (this) {
                if (participant == coordinator) participant = null;
            }
        };
    }

    @Override public ItemTransferLedger custody() { return Objects.requireNonNull(items); }

    @Override public CompletableFuture<Exchange> ready() { return access.copy(); }

    @Override public boolean canTrade(Player player) {
        return ShopAccess.canTrade(player, adminCreative.getAsBoolean());
    }

    @Override public CompletableFuture<DatabasePool.Page<Sale>> boxHistory(UUID box, UUID owner, int offset, int limit) {
        return database.thenCompose(db -> db.readPage("""
                SELECT t.buy,t.gross,t.tax,t.goods,j.created_ms FROM shop_box_trades t
                JOIN shop_escrow_journal j ON j.op_id=t.payout
                WHERE t.box=? AND t.owner=? AND t.state='SETTLED'
                """, "t.rowid DESC", offset, limit, p -> {
            p.setString(1, box.toString()).setString(2, owner.toString());
            return 3;
        }, row -> new Sale(row.getInt(1) == 1, row.getLong(2), row.getLong(3), row.getString(4), row.getLong(5))));
    }

    @Override public void recordLiquidationCheck(SqlSession session, UUID ticket, UUID box, UUID operation) {
        session.update("INSERT INTO shop_box_checks(ticket,box,op) VALUES(?,?,?)",
                p -> p.setString(1, ticket.toString()).setString(2, box.toString()).setString(3, operation.toString()));
    }

    // 快照只属于当前岛屿操作。还原遍历期间不访问数据库，也不持有其他岛的历史。
    CompletableFuture<Snapshot> snapshot(UUID island, boolean offline) {
        return database.thenCompose(db -> db.readAsync(s -> {
            var rows = new Object2LongOpenHashMap<History>();
            var snapshot = new Snapshot(island, rows);
            if (offline) {
                if (s.queryOne("SELECT 1 FROM sqlite_master WHERE type='table' AND name='shop_boxes'",
                        p -> {}, r -> true) == null) return snapshot;
                if (s.queryOne("SELECT 1 FROM shop_boxes WHERE island=? LIMIT 1",
                        p -> p.setString(1, island.toString()), r -> true) != null) {
                    throw new IllegalStateException("PlayerShop required to liquidate island " + island);
                }
            }
            s.forEachRow("SELECT world,pos,settled FROM shop_tombstones WHERE island=?",
                    p -> p.setString(1, island.toString()), r -> rows.put(
                            new History(UUID.fromString(r.getString(1)), r.getLong(2)), r.getLong(3)));
            if (!offline) s.forEachRow("""
                    SELECT world,pos,other FROM shop_boxes
                    WHERE island=? AND op IS NOT NULL AND state<>'TRANSFER'
                    """, p -> p.setString(1, island.toString()), r -> {
                var world = UUID.fromString(r.getString(1));
                rows.put(new History(world, r.getLong(2)), Long.MAX_VALUE);
                rows.put(new History(world, r.getLong(3)), Long.MAX_VALUE);
            });
            return snapshot;
        }));
    }

    @Override public Region region(UUID owner, UUID world, int x, int z) {
        var current = regions;
        return current == null ? new Region(null, true) : current.at(owner, world, x, z);
    }

    @Override public CompletableFuture<@Nullable Boolean> committed(UUID island, UUID op) {
        var current = regions;
        return current == null ? CompletableFuture.completedFuture(null) : current.committed(island, op);
    }
}
