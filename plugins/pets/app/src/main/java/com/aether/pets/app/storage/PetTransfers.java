package com.aether.pets.app.storage;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.pets.api.PetUserData.Equipment;
import com.aether.pets.api.PetUserData.Slot;
import com.aether.pets.api.PetUserData;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Durable item handoffs. Only READY rows may be delivered without manual review. */
public final class PetTransfers {
    private final DatabasePool pool;
    private static final String SELECT = """
            SELECT op_id,player_uuid,pet_id,slot_key,item_base64,state,actor,updated_ms,
                   frozen_from,reviewer,verdict
            FROM %3$s
            """;

    private final PetDatabaseCodec codec;
    private final PetMigrations sql;
    private final String insertOperation, reviewOperation, changeState, equipOperation, freezeOperation;
    private final String detail, claim, list;

    PetTransfers(DatabasePool pool, PetMigrations sql, PetDatabaseCodec codec) {
        this.pool = pool;
        this.codec = codec;
        this.sql = sql;
        String select = sql.sql(SELECT);
        detail = select + " WHERE op_id=?";
        claim = select + " WHERE player_uuid=? AND state='READY' ORDER BY updated_ms,op_id LIMIT 50";
        list = select.replace("item_base64", "''")
                + " WHERE state IN ('FROZEN','READY','TAKING','GIVING')"
                + " ORDER BY CASE WHEN state='FROZEN' THEN 0 ELSE 1 END,updated_ms,op_id LIMIT 50 OFFSET ?";
        insertOperation = sql.sql("""
                INSERT INTO %3$s
                (op_id,player_uuid,pet_id,slot_key,item_base64,state,actor,updated_ms)
                VALUES (?,?,?,?,?,?,?,?)
                """);
        reviewOperation = sql.sql("""
                    UPDATE %3$s SET state=?,reviewer=?,verdict=?,updated_ms=?
                    WHERE op_id=? AND state='FROZEN' AND verdict IS NULL
                    """);
        changeState = sql.sql("""
                UPDATE %3$s SET state=?,actor=?,updated_ms=? WHERE op_id=? AND state=?
                """);
        equipOperation = sql.sql("""
                    UPDATE %3$s SET state='EQUIPPED',updated_ms=?
                    WHERE op_id=? AND player_uuid=? AND pet_id=? AND slot_key=? AND item_base64=? AND state='TAKING'
                    """);
        freezeOperation = sql.sql("""
                UPDATE %3$s SET frozen_from=state,state='FROZEN',verdict=NULL
                WHERE op_id=? AND state IN ('TAKING','GIVING')
                """);
    }

    /** A single inventory withdrawal or return, with an immutable item payload. */
    public record Ticket(UUID id, UUID player, Slot key, String bytes, String state, String actor, long time, String review) {
        public String summary() {
            return id + " " + state + " " + player + " " + key.pet() + "/" + key.name()
                    + " " + actor + " " + java.time.Instant.ofEpochMilli(time) + review;
        }
    }

    public CompletableFuture<UUID> reserve(UUID player, Slot key, String bytes) {
        return pool.writeAsync(s -> insert(s, player, key, bytes, "TAKING"));
    }

    private UUID insert(SqlSession s, UUID player, Slot key, String bytes, String state) {
        UUID id = UUID.randomUUID();
        s.update(insertOperation, p -> p.setString(1, id.toString()).setString(2, player.toString())
                .setString(3, key.pet()).setString(4, key.name()).setString(5, bytes)
                .setString(6, state).setString(7, player.toString()).setLong(8, System.currentTimeMillis()));
        return id;
    }

    public CompletableFuture<Boolean> transition(UUID id, String from, String to, String actor) {
        if (from.equals("FROZEN") && (to.equals("READY") || to.equals("DONE"))) {
            return pool.writeAsync(s -> s.update(reviewOperation, p -> p.setString(1, to).setString(2, actor).setString(3, to)
                    .setLong(4, System.currentTimeMillis()).setString(5, id.toString())) == 1);
        }
        boolean settled = to.equals("READY") || to.equals("DONE");
        boolean allowed = from.equals("TAKING") && (to.equals("VOID") || settled)
                || from.equals("READY") && to.equals("GIVING") || from.equals("GIVING") && settled;
        if (!allowed) return CompletableFuture.failedFuture(new IllegalArgumentException("Illegal transfer"));
        return pool.writeAsync(s -> change(s, id, from, to, actor));
    }

    private boolean change(SqlSession s, UUID id, String from, String to, String actor) {
        return s.update(changeState, p -> p.setString(1, to).setString(2, actor).setLong(3, System.currentTimeMillis())
                .setString(4, id.toString()).setString(5, from)) == 1;
    }

    public CompletableFuture<List<Ticket>> pending(@Nullable UUID owner, @Nullable UUID operation) {
        return query(owner, operation, 0);
    }

    public CompletableFuture<List<Ticket>> page(int page) {
        if (page < 1) throw new IllegalArgumentException("Invalid page");
        return query(null, null, (page - 1L) * 50);
    }

    private CompletableFuture<List<Ticket>> query(@Nullable UUID owner, @Nullable UUID operation, long offset) {
        return pool.readAsync(s -> tickets(s, owner, operation, offset));
    }

    private List<Ticket> tickets(SqlSession s, @Nullable UUID owner, @Nullable UUID operation, long offset) {
        String statement = operation != null ? detail : owner != null ? claim : list;
        return s.queryList(statement, p -> {
            if (operation != null) p.setString(1, operation.toString());
            else if (owner != null) p.setString(1, owner.toString());
            else p.setLong(1, offset);
        }, row -> new Ticket(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)),
                        new Slot(row.getString(3), row.getString(4)), row.getString(5), row.getString(6),
                        row.getString(7), row.getLong(8), review(row)));
    }

    /** Return outstanding entitlements from the same transaction, including older full-inventory returns. */
    public CompletableFuture<List<Ticket>> commit(PetUserData before, PetUserData after, @Nullable UUID withdrawal) {
        return pool.writeAsync(s -> {
            UUID player = before.uuid();
            if (!player.equals(after.uuid())) throw new IllegalArgumentException("Owner changed");
            if (!codec.equipment(s, player.toString()).equals(before.customEquipment())) {
                throw new IllegalStateException("Stale equipment snapshot");
            }
            verifyWithdrawal(s, before, after, withdrawal);
            for (var old : before.customEquipment().entrySet()) {
                var previous = old.getValue();
                if (previous.withdrawn() && previous != after.customEquipment().get(old.getKey())) {
                    insert(s, player, old.getKey(), previous.bytes(), "READY");
                }
            }
            replaceEquipment(s, player.toString(), after.customEquipment());
            return tickets(s, player, null, 0);
        });
    }

    private void verifyWithdrawal(SqlSession s, PetUserData before, PetUserData after, @Nullable UUID id) {
        for (var entry : after.customEquipment().entrySet()) {
            Slot key = entry.getKey();
            Equipment item = entry.getValue();
            if (!item.withdrawn() || item == before.customEquipment().get(key)) continue;
            if (id == null || s.update(equipOperation, p -> p.setLong(1, System.currentTimeMillis()).setString(2, id.toString())
                    .setString(3, before.uuid().toString()).setString(4, key.pet())
                    .setString(5, key.name()).setString(6, item.bytes())) != 1) {
                throw new IllegalStateException("Missing or consumed withdrawal");
            }
        }
    }

    private void replaceEquipment(SqlSession s, String uuid, Map<Slot, Equipment> next) {
        s.update(sql.deleteEquipment, p -> p.setString(1, uuid));
        if (next.isEmpty()) return;
        s.batch(sql.insertEquipment, List.copyOf(next.entrySet()), (p, entry) ->
                p.setString(1, uuid).setString(2, entry.getKey().pet()).setString(3, entry.getKey().name())
                        .setString(4, entry.getValue().bytes()).setBoolean(5, entry.getValue().withdrawn())
                        .setString(6, entry.getValue().material()));
    }

    private static String review(SqlRow row) {
        String origin = row.nullableString(9);
        if (origin == null) return "";
        String by = row.nullableString(10);
        return " from " + origin + (by == null || row.nullableString(11) == null ? "" : " reviewed by " + by + " -> " + row.getString(11));
    }

    /** Preserves uncertain ownership on failures between a durable reservation and its acknowledgement. */
    public <T> CompletableFuture<T> guard(UUID id, CompletableFuture<T> work) {
        return work.exceptionallyCompose(error -> pool.writeAsync(s -> s.update(freezeOperation, p -> p.setString(1, id.toString()))).thenCompose(ignored -> CompletableFuture.failedFuture(error)));
    }

    public CompletableFuture<Map<Slot, Equipment>> equipment(UUID player) {
        return pool.readAsync(s -> codec.equipment(s, player.toString()));
    }

    /** A retired entity task never entered its inventory supplier. */
    public CompletableFuture<Boolean> inventory(UUID id, String state, UUID actor, CompletableFuture<Boolean> task) {
        return task.exceptionallyCompose(error -> {
            if (!task.isCancelled()) return CompletableFuture.failedFuture(error);
            String target = state.equals("TAKING") ? "VOID" : "READY";
            return transition(id, state, target, actor.toString()).thenCompose(changed ->
                    CompletableFuture.failedFuture(error));
        });
    }
}
