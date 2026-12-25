package com.aether.gameplay.player;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlDialect;
import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Durable two-phase physical item transfer ledger backed by {@link DatabasePool}.
 * Tracks inventory withdrawals and return entitlements across restarts and multiple SQL dialects.
 */
public final class ItemTransferLedger {

    /** Lifecycle state of a physical item transfer ticket. */
    public enum State {
        TAKING,
        EQUIPPED,
        VOID,
        READY,
        GIVING,
        DONE,
        FROZEN;

        static State parse(String raw) {
            return valueOf(raw);
        }
    }

    /** Immutable transfer ticket representing a single inventory withdrawal or return entitlement. */
    public record Ticket(
            UUID id,
            UUID owner,
            String scope,
            String slot,
            String payload,
            State state,
            String actor,
            long updatedMs,
            String review
    ) {
        /** Returns a single-line administrative summary omitting the item payload. */
        public String summary() {
            return id + " " + state + " " + owner + " " + scope + "/" + slot
                    + " " + actor + " " + Instant.ofEpochMilli(updatedMs) + review;
        }
    }

    private static final int PAGE_SIZE = 50;
    private static final String SELECT_COLS = """
            SELECT op_id, owner_uuid, scope_id, slot_key, item_base64, state, actor, updated_ms,
                   frozen_from, reviewer, verdict
            FROM %s
            """;

    private final DatabasePool pool;
    private final String rawTable;
    private final String table;
    private final String detailSql;
    private final String claimSql;
    private final String listSql;
    private final String insertSql;
    private final String reviewSql;
    private final String changeSql;
    private final String consumeSql;
    private final String freezeSql;
    private final String freezeAllSql;
    private final String pruneSql;

    /** Creates a ledger operating against {@code tableName} in {@code pool}. */
    public ItemTransferLedger(DatabasePool pool, String tableName) {
        this.pool = Objects.requireNonNull(pool, "pool");
        DatabaseConfig.validateIdentifier(tableName);
        this.rawTable = tableName;
        SqlDialect dialect = pool.dialect();
        this.table = quote(dialect, rawTable);
        String select = SELECT_COLS.formatted(table);
        this.detailSql = select + " WHERE op_id=?";
        this.claimSql = select + " WHERE owner_uuid=? AND state='READY' ORDER BY updated_ms, op_id LIMIT " + PAGE_SIZE;
        this.listSql = select.replace("item_base64", "''")
                + " WHERE state IN ('FROZEN','READY','TAKING','GIVING')"
                + " ORDER BY CASE WHEN state='FROZEN' THEN 0 ELSE 1 END, updated_ms, op_id LIMIT " + PAGE_SIZE + " OFFSET ?";
        this.insertSql = "INSERT INTO " + table
                + " (op_id, owner_uuid, scope_id, slot_key, item_base64, state, actor, updated_ms)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        this.reviewSql = "UPDATE " + table
                + " SET state=?, reviewer=?, verdict=?, updated_ms=?"
                + " WHERE op_id=? AND state='FROZEN' AND verdict IS NULL";
        this.changeSql = "UPDATE " + table
                + " SET state=?, actor=?, updated_ms=? WHERE op_id=? AND state=?";
        this.consumeSql = "UPDATE " + table
                + " SET state='EQUIPPED', updated_ms=?"
                + " WHERE op_id=? AND owner_uuid=? AND scope_id=? AND slot_key=? AND item_base64=? AND state='TAKING'";
        this.freezeSql = "UPDATE " + table
                + " SET frozen_from=state, state='FROZEN', verdict=NULL"
                + " WHERE op_id=? AND state IN ('TAKING','GIVING')";
        this.freezeAllSql = "UPDATE " + table
                + " SET verdict=NULL, frozen_from=state, state='FROZEN'"
                + " WHERE state IN ('TAKING','GIVING')";
        this.pruneSql = "DELETE FROM " + table
                + " WHERE state IN ('DONE','VOID','EQUIPPED') AND updated_ms < ?";
    }

    /** Returns dialect-compatible DDL statements creating the ledger table and its lookup indexes. */
    public List<String> schemaDdl() {
        return schemaDdl(pool.dialect(), rawTable);
    }

    /** Returns dialect-compatible DDL statements for {@code tableName} under {@code dialect}. */
    public static List<String> schemaDdl(SqlDialect dialect, String tableName) {
        Objects.requireNonNull(dialect, "dialect");
        DatabaseConfig.validateIdentifier(tableName);
        String tbl = quote(dialect, tableName);
        String idxOwner = quote(dialect, tableName + "_owner_state");
        String idxState = quote(dialect, tableName + "_state");
        if (dialect == SqlDialect.MARIADB) {
            String tail = ",\n    INDEX " + idxOwner + " (owner_uuid, state, updated_ms, op_id),\n    INDEX "
                    + idxState + " (state, updated_ms, op_id)\n)";
            return List.of(createTableSql(tbl, "LONGTEXT", tail));
        }
        String idx1 = "CREATE INDEX IF NOT EXISTS " + idxOwner
                + " ON " + tbl + " (owner_uuid, state, updated_ms, op_id)";
        String idx2 = "CREATE INDEX IF NOT EXISTS " + idxState
                + " ON " + tbl + " (state, updated_ms, op_id)";
        return List.of(createTableSql(tbl, "TEXT", "\n)"), idx1, idx2);
    }

    private static String createTableSql(String tbl, String payloadType, String closing) {
        return """
                CREATE TABLE IF NOT EXISTS %s (
                    op_id VARCHAR(36) PRIMARY KEY,
                    owner_uuid VARCHAR(36) NOT NULL,
                    scope_id VARCHAR(128) NOT NULL,
                    slot_key VARCHAR(32) NOT NULL,
                    item_base64 %s NOT NULL,
                    state VARCHAR(16) NOT NULL,
                    actor VARCHAR(64) NOT NULL,
                    updated_ms BIGINT NOT NULL,
                    frozen_from VARCHAR(16),
                    reviewer VARCHAR(64),
                    verdict VARCHAR(16)%s
                """.formatted(tbl, payloadType, closing);
    }

    /** Freezes any in-flight {@code TAKING} or {@code GIVING} rows left behind by an unclean shutdown. */
    public void freezeInFlightOnStartup() {
        pool.writeTransactionVoid(session -> session.execute(freezeAllSql));
    }

    /** Deletes settled ({@code DONE}, {@code VOID}, {@code EQUIPPED}) tickets older than {@code olderThanMs}. */
    public int pruneSettled(long olderThanMs) {
        return pool.writeTransaction(session -> session.update(pruneSql, p -> p.setLong(1, olderThanMs)));
    }

    /** Inserts a new {@code TAKING} reservation ticket and returns its ID. */
    public CompletableFuture<UUID> reserve(UUID owner, String scope, String slot, String payload) {
        return pool.writeAsync(session -> insert(session, owner, scope, slot, payload, State.TAKING));
    }

    /** Transitions a ticket between permitted lifecycle states or records an admin review verdict. */
    public CompletableFuture<Boolean> transition(UUID id, State from, State to, String actor) {
        if (from == State.FROZEN && (to == State.READY || to == State.DONE)) {
            return pool.writeAsync(session -> session.update(reviewSql, p -> p.setString(1, to.name())
                    .setString(2, actor).setString(3, to.name())
                    .setLong(4, System.currentTimeMillis()).setString(5, id.toString())) == 1);
        }
        boolean settled = to == State.READY || to == State.DONE;
        boolean allowed = (from == State.TAKING && (to == State.VOID || settled))
                || (from == State.READY && to == State.GIVING)
                || (from == State.GIVING && settled);
        if (!allowed) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Illegal transfer " + from + " -> " + to));
        }
        return pool.writeAsync(session -> session.update(changeSql, p -> p.setString(1, to.name())
                .setString(2, actor).setLong(3, System.currentTimeMillis())
                .setString(4, id.toString()).setString(5, from.name())) == 1);
    }

    /** Queries up to 50 {@code READY} return entitlements for {@code owner}. */
    public CompletableFuture<List<Ticket>> readyForOwner(UUID owner) {
        Objects.requireNonNull(owner, "owner");
        return pool.readAsync(session -> tickets(session, owner, null, 0L));
    }

    /** Queries a specific ticket by {@code operation}, or {@code null} if absent. */
    public CompletableFuture<@Nullable Ticket> findById(UUID operation) {
        Objects.requireNonNull(operation, "operation");
        return pool.readAsync(session -> {
            List<Ticket> rows = tickets(session, null, operation, 0L);
            return rows.isEmpty() ? null : rows.getFirst();
        });
    }

    /** Queries a 1-based page of open tickets with payloads omitted. */
    public CompletableFuture<List<Ticket>> page(int page) {
        if (page < 1) {
            throw new IllegalArgumentException("Invalid page: " + page);
        }
        return pool.readAsync(session -> tickets(session, null, null, (page - 1L) * PAGE_SIZE));
    }

    /** Consumes a {@code TAKING} reservation inside an active write transaction, throwing if missing or mismatched. */
    public void consumeWithdrawal(
            SqlSession session, UUID id, UUID owner, String scope, String slot, String payload
    ) {
        int updated = session.update(consumeSql, p -> p.setLong(1, System.currentTimeMillis())
                .setString(2, id.toString()).setString(3, owner.toString())
                .setString(4, scope).setString(5, slot).setString(6, payload));
        if (updated != 1) {
            throw new IllegalStateException("Missing or consumed withdrawal");
        }
    }

    /** Inserts a {@code READY} return entitlement inside an active write transaction. */
    public UUID issueReady(SqlSession session, UUID owner, String scope, String slot, String payload) {
        return insert(session, owner, scope, slot, payload, State.READY);
    }

    /** Reads up to 50 {@code READY} return entitlements for {@code owner} inside an active transaction. */
    public List<Ticket> queryReady(SqlSession session, UUID owner) {
        return tickets(session, owner, null, 0L);
    }

    /** Freezes {@code id} when {@code work} fails, always propagating the original failure with any freeze error suppressed. */
    public <T> CompletableFuture<T> guard(UUID id, CompletableFuture<T> work) {
        return work.exceptionallyCompose(error -> pool.writeAsync(session ->
                        session.update(freezeSql, p -> p.setString(1, id.toString())))
                .handle((ignored, freezeError) -> {
                    if (freezeError != null) {
                        error.addSuppressed(freezeError);
                    }
                    return null;
                })
                .thenCompose(ignored -> CompletableFuture.failedFuture(error)));
    }

    /** Releases a reservation when a scheduled entity inventory task is cancelled prior to execution. */
    public CompletableFuture<Boolean> inventory(UUID id, State state, UUID actor, CompletableFuture<Boolean> task) {
        if (state != State.TAKING && state != State.GIVING) {
            throw new IllegalArgumentException("Expected TAKING or GIVING: " + state);
        }
        return task.exceptionallyCompose(error -> {
            if (!task.isCancelled()) {
                return CompletableFuture.failedFuture(error);
            }
            State target = state == State.TAKING ? State.VOID : State.READY;
            return transition(id, state, target, actor.toString())
                    .handle((changed, txError) -> {
                        if (txError != null) {
                            error.addSuppressed(txError);
                        }
                        return null;
                    })
                    .thenCompose(ignored -> CompletableFuture.failedFuture(error));
        });
    }

    private UUID insert(SqlSession session, UUID owner, String scope, String slot, String payload, State state) {
        UUID id = UUID.randomUUID();
        session.update(insertSql, p -> p.setString(1, id.toString()).setString(2, owner.toString())
                .setString(3, scope).setString(4, slot).setString(5, payload)
                .setString(6, state.name()).setString(7, owner.toString())
                .setLong(8, System.currentTimeMillis()));
        return id;
    }

    private List<Ticket> tickets(SqlSession session, @Nullable UUID owner, @Nullable UUID operation, long offset) {
        String statement = operation != null ? detailSql : owner != null ? claimSql : listSql;
        return session.queryList(statement, p -> {
            if (operation != null) {
                p.setString(1, operation.toString());
            } else if (owner != null) {
                p.setString(1, owner.toString());
            } else {
                p.setLong(1, offset);
            }
        }, ItemTransferLedger::readTicket);
    }

    private static Ticket readTicket(SqlRow row) {
        return new Ticket(
                UUID.fromString(row.getString(1)),
                UUID.fromString(row.getString(2)),
                row.getString(3),
                row.getString(4),
                row.getString(5),
                State.parse(row.getString(6)),
                row.getString(7),
                row.getLong(8),
                formatReview(row)
        );
    }

    private static String formatReview(SqlRow row) {
        String origin = row.nullableString(9);
        if (origin == null) {
            return "";
        }
        String reviewer = row.nullableString(10);
        String verdict = row.nullableString(11);
        if (reviewer == null || verdict == null) {
            return " from " + origin;
        }
        return " from " + origin + " reviewed by " + reviewer + " -> " + verdict;
    }

    private static String quote(SqlDialect dialect, String identifier) {
        String q = dialect == SqlDialect.MARIADB ? "`" : "\"";
        return q + identifier + q;
    }
}
