package com.aether.shop.addon.playershop;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.shop.api.RegionLiquidationCoordinator.Change;
import com.aether.shop.api.ShopStorage;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** 物理箱位的准备记录在清空前落盘。只有确认清空的行才能结转。 */
record BoxStore(DatabasePool pool, ShopStorage storage) {
    private static final String COLUMNS = "id,owner,island,world,pos,other,type,sample,coin,buy,sell,version,paused";
    private static final String SELECT = "SELECT " + COLUMNS + " FROM shop_boxes";
    private static final String SELECT_SAVED = "SELECT " + COLUMNS + ",state,stamp,pending_half FROM shop_boxes";
    private static final String SELECT_PENDING = "SELECT " + COLUMNS + ",state,op,successor FROM shop_boxes";

    private ItemTransferLedger items() { return storage.custody(); }

    CompletableFuture<Void> migrate() {
        return pool.migrateAsync("playershop", List.of(new SchemaMigration(
                1, "Player shop containers and liquidation records", List.of("""
                        CREATE TABLE shop_boxes(
                          id TEXT PRIMARY KEY, owner TEXT NOT NULL, island TEXT, world TEXT NOT NULL,
                          pos INTEGER NOT NULL, other INTEGER NOT NULL, type TEXT NOT NULL, sample TEXT NOT NULL,
                          coin TEXT NOT NULL, buy INTEGER NOT NULL, sell INTEGER NOT NULL, version INTEGER NOT NULL,
                          state TEXT NOT NULL, op TEXT, successor TEXT, paused INTEGER NOT NULL,
                          stamp TEXT, pending_half INTEGER,
                          UNIQUE(world, pos), UNIQUE(world, other))
                        """,
                        "CREATE INDEX shop_pending ON shop_boxes(op) WHERE op IS NOT NULL",
                        "CREATE INDEX shop_island ON shop_boxes(island, state)",
                        """
                        CREATE TABLE shop_box_actions(
                          box TEXT NOT NULL, version INTEGER NOT NULL, actor TEXT NOT NULL,
                          action TEXT NOT NULL, stamp TEXT, at_ms INTEGER NOT NULL, PRIMARY KEY(box, version))
                        """, """
                        CREATE TABLE shop_liquidation(
                          op TEXT NOT NULL, box TEXT NOT NULL, slot INTEGER NOT NULL, payload TEXT,
                          source TEXT NOT NULL UNIQUE, delivery TEXT UNIQUE, PRIMARY KEY(op, box, slot))
                        """, """
                        CREATE TABLE shop_tombstones(
                          island TEXT NOT NULL, world TEXT NOT NULL, pos INTEGER NOT NULL, settled INTEGER NOT NULL,
                          PRIMARY KEY(island, world, pos))
                        """)))).thenAccept(v -> {});
    }

    static Box read(SqlRow r) {
        var address = new Box.Address(UUID.fromString(r.getString(4)), r.getLong(5), r.getLong(6), r.getString(7));
        var terms = new Box.Terms(r.getString(8), CurrencyId.of(r.getString(9)), r.getLong(10), r.getLong(11), r.getInt(13) != 0);
        var id = r.nullableString(3);
        return new Box(UUID.fromString(r.getString(1)), UUID.fromString(r.getString(2)),
                id == null ? null : UUID.fromString(id), address, terms, r.getLong(12));
    }

    record Saved(Box box, String state, @Nullable UUID stamp, @Nullable Long half) {}

    CompletableFuture<List<Saved>> load(String after, int limit) {
        return pool.readAsync(s -> s.queryList(SELECT_SAVED + " WHERE id>? ORDER BY id LIMIT ?",
                p -> p.setString(1, after).setInt(2, limit), r -> new Saved(read(r), r.getString(14),
                        r.nullableString(15) == null ? null : UUID.fromString(r.getString(15)),
                        r.nullableString(16) == null ? null : r.getLong(16))));
    }

    CompletableFuture<Boolean> active(Box box) {
        return pool.readAsync(s -> s.queryOne("SELECT 1 FROM shop_boxes WHERE id=? AND version=? AND state='ACTIVE'",
                p -> p.setString(1, box.id().toString()).setLong(2, box.version()), r -> true) != null);
    }

    static final class QuotaExceeded extends RuntimeException {
        final boolean region;
        final int current;
        final int limit;

        QuotaExceeded(boolean region, int current, int limit) {
            super((region ? "Region" : "Player") + " shop limit reached: " + current + "/" + limit);
            this.region = region;
            this.current = current;
            this.limit = limit;
        }
    }

    CompletableFuture<Void> create(Box box, int playerCap, int regionCap) {
        var a = box.address();
        var t = box.terms();
        return pool.writeVoidAsync(s -> {
            if (playerCap != Integer.MAX_VALUE) {
                int owned = Objects.requireNonNull(s.queryOne(
                        "SELECT COUNT(*) FROM shop_boxes WHERE owner=? AND state IN ('ACTIVE','TRADING','EXPANDING')",
                        p -> p.setString(1, box.owner().toString()), r -> r.getInt(1)));
                if (owned >= playerCap) throw new QuotaExceeded(false, owned, playerCap);
            }
            if (box.island() != null && regionCap != Integer.MAX_VALUE) {
                int inRegion = Objects.requireNonNull(s.queryOne(
                        "SELECT COUNT(*) FROM shop_boxes WHERE island=? AND state IN ('ACTIVE','TRADING','EXPANDING')",
                        p -> p.setString(1, box.island().toString()), r -> r.getInt(1)));
                if (inRegion >= regionCap) throw new QuotaExceeded(true, inRegion, regionCap);
            }
            check(s.update("""
                    INSERT INTO shop_boxes(id,owner,island,world,pos,other,type,sample,coin,buy,sell,version,state,op,successor,paused,stamp,pending_half)
                    SELECT ?,?,?,?,?,?,?,?,?,?,?,?,'ACTIVE',NULL,NULL,0,NULL,NULL
                    WHERE NOT EXISTS (SELECT 1 FROM shop_boxes WHERE world=? AND (pos IN (?,?) OR other IN (?,?)))
                    """, p -> p.setString(1, box.id().toString()).setString(2, box.owner().toString())
                    .setString(3, Objects.toString(box.island(), null)).setString(4, a.world().toString())
                    .setLong(5, a.main()).setLong(6, a.other()).setString(7, a.type()).setString(8, t.sample())
                    .setString(9, t.coin().code()).setLong(10, t.buy()).setLong(11, t.sell()).setLong(12, box.version())
                    .setString(13, a.world().toString()).setLong(14, a.main()).setLong(15, a.other())
                    .setLong(16, a.main()).setLong(17, a.other())));
        });
    }

    CompletableFuture<Box> update(Box box, Box next) {
        return pool.writeAsync(s -> {
            var t = next.terms();
            check(s.update("UPDATE shop_boxes SET buy=?,sell=?,paused=?,version=? WHERE id=? AND version=? AND state='ACTIVE'",
                    p -> p.setLong(1, t.buy()).setLong(2, t.sell()).setInt(3, t.paused() ? 1 : 0)
                            .setLong(4, next.version()).setString(5, box.id().toString()).setLong(6, box.version())));
            return next;
        });
    }

    CompletableFuture<Void> repair(Box box, Box next, UUID stamp, UUID actor) {
        return pool.writeVoidAsync(s -> {
            check(s.update("""
                    UPDATE shop_boxes SET stamp=?,pos=?,other=?,version=?,pending_half=NULL,state='ACTIVE',paused=1
                    WHERE id=? AND version=? AND state IN ('ACTIVE','EXPANDING') AND NOT EXISTS (
                    SELECT 1 FROM shop_boxes WHERE id<>? AND world=? AND (pos IN (?,?) OR other IN (?,?)))
                    """, p -> p.setString(1, stamp.toString()).setLong(2, next.address().main()).setLong(3, next.address().other())
                    .setLong(4, next.version()).setString(5, box.id().toString()).setLong(6, box.version())
                    .setString(7, box.id().toString()).setString(8, next.address().world().toString())
                    .setLong(9, next.address().main()).setLong(10, next.address().other())
                    .setLong(11, next.address().main()).setLong(12, next.address().other())));
            audit(s, box, actor, "RECONCILE", stamp);
        });
    }

    CompletableFuture<Box> expand(Box box, long adjacent) {
        var next = box.expand(adjacent);
        return pool.writeAsync(s -> {
            check(s.update("""
                    UPDATE shop_boxes SET pos=?,other=?,version=version+1,state='ACTIVE',pending_half=NULL
                    WHERE id=? AND version=? AND state='ACTIVE' AND pos=other AND pos=?
                    AND NOT EXISTS (SELECT 1 FROM shop_boxes WHERE world=? AND (pos=? OR other=?))
                    """, p -> p.setLong(1, next.address().main()).setLong(2, next.address().other())
                    .setString(3, box.id().toString()).setLong(4, box.version()).setLong(5, box.address().main())
                    .setString(6, box.address().world().toString()).setLong(7, adjacent).setLong(8, adjacent)));
            return next;
        });
    }

    private static void audit(SqlSession s, Box box, UUID actor, String action, @Nullable UUID stamp) {
        s.update("INSERT INTO shop_box_actions(box,version,actor,action,stamp,at_ms) VALUES(?,?,?,?,?,?)",
                p -> p.setString(1, box.id().toString()).setLong(2, box.version()).setString(3, actor.toString())
                        .setString(4, action).setString(5, stamp == null ? null : stamp.toString())
                        .setLong(6, System.currentTimeMillis()));
    }

    CompletableFuture<Void> remove(Box box, UUID actor) {
        return pool.writeVoidAsync(s -> {
            check(s.update("DELETE FROM shop_boxes WHERE id=? AND state IN ('ACTIVE','EXPANDING') AND version=?",
                    p -> p.setString(1, box.id().toString()).setLong(2, box.version())));
            audit(s, box, actor, "REMOVE", null);
            tombstone(s, box, System.currentTimeMillis());
        });
    }

    static void check(int rows) {
        if (rows != 1) throw new IllegalStateException("Concurrent container change");
    }

    static void tombstone(SqlSession s, Box box, long time) {
        if (box.island() == null) return;
        var a = box.address();
        for (long pos : a.positions()) {
            s.update("""
                    INSERT INTO shop_tombstones(island,world,pos,settled) VALUES(?,?,?,?)
                    ON CONFLICT(island,world,pos) DO UPDATE SET settled=MAX(settled,excluded.settled)
                    """, p -> p.setString(1, box.island().toString()).setString(2, a.world().toString())
                    .setLong(3, pos).setLong(4, time));
        }
    }

    CompletableFuture<List<Box>> activeOn(UUID island) {
        return pool.readAsync(s -> s.queryList(SELECT + " WHERE island=? AND state='ACTIVE' AND op IS NULL",
                p -> p.setString(1, island.toString()), BoxStore::read));
    }

    CompletableFuture<List<Pending>> freeze(Change change) {
        return pool.writeAsync(s -> {
            String island = change.island().toString();
            if (s.queryOne("SELECT 1 FROM shop_boxes WHERE island=? AND state<>'ACTIVE' LIMIT 1",
                    p -> p.setString(1, island), r -> true) != null) throw new IllegalStateException("Pending physical delivery");
            var boxes = s.queryList(SELECT + " WHERE island=?", p -> p.setString(1, island), BoxStore::read);
            var pending = new ArrayList<Pending>(boxes.size());
            for (var box : boxes) {
                UUID successor = change.nextOwner(box.owner());
                String state = successor == null ? "DRAIN" : "TRANSFER";
                pending.add(new Pending(box, state, change.operation(), successor));
                check(s.update("UPDATE shop_boxes SET state=?,op=?,successor=? WHERE id=? AND state='ACTIVE'",
                        p -> p.setString(1, state).setString(2, change.operation().toString())
                                .setString(3, Objects.toString(successor, null)).setString(4, box.id().toString())));
            }
            return pending;
        });
    }

    CompletableFuture<Void> reserve(Box box, UUID operation, List<Box.Slot> slots) {
        String op = operation.toString();
        return pool.writeVoidAsync(s -> {
            phase(s, box, op, "DRAIN", "TAKING");
            for (var slot : slots) {
                UUID ticket = items().reserve(s, box.owner(), op, box.id() + "/" + slot.index(), slot.payload());
                s.update("INSERT INTO shop_liquidation(op,box,slot,payload,source,delivery) VALUES(?,?,?,?,?,NULL)",
                        p -> p.setString(1, op).setString(2, box.id().toString()).setInt(3, slot.index())
                                .setString(4, slot.payload()).setString(5, ticket.toString()));
            }
        });
    }

    static void phase(SqlSession s, Box box, String op, String before, String after) {
        check(s.update("UPDATE shop_boxes SET state=? WHERE id=? AND op=? AND state=?",
                p -> p.setString(1, after).setString(2, box.id().toString()).setString(3, op).setString(4, before)));
    }

    CompletableFuture<Void> drained(Box box, UUID operation) {
        String op = operation.toString();
        return pool.writeVoidAsync(s -> {
            phase(s, box, op, "TAKING", "STAGED_LIQUIDATION");
            s.forEachRow("SELECT slot,payload,source FROM shop_liquidation WHERE op=? AND box=?",
                    p -> p.setString(1, op).setString(2, box.id().toString()),
                    r -> items().consumeWithdrawal(s, UUID.fromString(r.getString(3)), box.owner(), op,
                            box.id() + "/" + r.getInt(1), r.getString(2)));
        });
    }

    record Pending(Box box, String state, UUID operation, @Nullable UUID successor) {}

    record Frozen(UUID operation, UUID island) {}

    CompletableFuture<List<Frozen>> frozen() {
        return pool.readAsync(s -> s.queryList("SELECT DISTINCT op,island FROM shop_boxes WHERE op IS NOT NULL",
                SqlSession.ParamBinder.NONE, r -> new Frozen(UUID.fromString(r.getString(1)), UUID.fromString(r.getString(2)))));
    }

    CompletableFuture<List<Pending>> pending(UUID operation) {
        return pool.readAsync(s -> s.queryList(SELECT_PENDING + " WHERE op=?", p -> p.setString(1, operation.toString()),
                r -> new Pending(read(r), r.getString(14), UUID.fromString(r.getString(15)),
                        r.nullableString(16) == null ? null : UUID.fromString(r.getString(16)))));
    }

    CompletableFuture<Void> finishRestore(Pending pending) {
        String op = pending.operation().toString();
        String key = pending.box().id().toString();
        String expected = switch (pending.state()) {
            case "STAGED_LIQUIDATION" -> "RESTORING";
            case "TRANSFER", "DRAIN" -> pending.state();
            default -> throw new IllegalStateException("Ambiguous physical recovery");
        };
        return pool.writeVoidAsync(s -> {
            check(s.update("""
                    UPDATE shop_boxes SET state='ACTIVE',op=NULL,successor=NULL
                    WHERE id=? AND op=? AND version=? AND state=?
                    """, p -> p.setString(1, key).setString(2, op).setLong(3, pending.box().version()).setString(4, expected)));
            s.update("DELETE FROM shop_liquidation WHERE op=? AND box=?", p -> p.setString(1, op).setString(2, key));
        });
    }

    static List<Box.Slot> slots(SqlSession s, Box box, String op) {
        return s.queryList("SELECT slot,payload FROM shop_liquidation WHERE op=? AND box=? ORDER BY slot",
                p -> p.setString(1, op).setString(2, box.id().toString()), r -> new Box.Slot(r.getInt(1), r.getString(2)));
    }

    // 还原过程中宕机时，保留原扣取记录，逐槽另记待裁决的还原凭据。
    CompletableFuture<Void> freezeUnknown(Pending pending) {
        return pool.writeVoidAsync(s -> {
            var box = pending.box();
            var op = pending.operation().toString();
            var key = box.id().toString();
            var state = s.queryOne("SELECT state FROM shop_boxes WHERE id=? AND op=?",
                    p -> p.setString(1, key).setString(2, op), r -> r.getString(1));
            if (state == null) return;
            if (!state.equals("TAKING") && !state.equals("RESTORING")) throw new IllegalStateException("Unexpected phase " + state);
            var slots = slots(s, box, op);
            for (var slot : slots) {
                var ticket = state.equals("TAKING") ? s.queryOne(
                        "SELECT source FROM shop_liquidation WHERE op=? AND box=? AND slot=?",
                        p -> p.setString(1, op).setString(2, key).setInt(3, slot.index()), r -> UUID.fromString(r.getString(1)))
                        : items().reserve(s, box.owner(), op, "restore/" + slot.index(), slot.payload());
                items().freeze(s, Objects.requireNonNull(ticket));
                storage.recordLiquidationCheck(s, ticket, box.id(), pending.operation());
            }
            check(s.update("UPDATE shop_boxes SET state=?,op=NULL,successor=NULL WHERE id=? AND op=?",
                    p -> p.setString(1, slots.isEmpty() ? "ACTIVE" : "FROZEN").setString(2, key).setString(3, op)));
        });
    }

    void settle(SqlSession s, Pending pending, long time) {
        Box box = pending.box();
        String op = pending.operation().toString();
        if ("TRANSFER".equals(pending.state())) {
            check(s.update("""
                    UPDATE shop_boxes SET owner=successor,version=version+1,state='ACTIVE',successor=NULL,op=NULL
                    WHERE id=? AND op=? AND state='TRANSFER'
                    """, p -> p.setString(1, box.id().toString()).setString(2, op)));
            return;
        }
        check(s.update("DELETE FROM shop_boxes WHERE id=? AND op=? AND state='STAGED_LIQUIDATION'",
                p -> p.setString(1, box.id().toString()).setString(2, op)));
        for (var slot : slots(s, box, op)) {
            var ticket = items().issueReady(s, box.owner(), op, box.id() + "/" + slot.index(), slot.payload());
            check(s.update("UPDATE shop_liquidation SET delivery=?,payload=NULL WHERE op=? AND box=? AND slot=? AND delivery IS NULL",
                    p -> p.setString(1, ticket.toString()).setString(2, op).setString(3, box.id().toString()).setInt(4, slot.index())));
        }
        tombstone(s, box, time);
    }
}
