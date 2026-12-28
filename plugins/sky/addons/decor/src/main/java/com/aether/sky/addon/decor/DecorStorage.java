package com.aether.sky.addon.decor;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlSession;
import com.aether.sky.addon.decor.DecorPlugin.Action;
import com.aether.sky.addon.decor.DecorPlugin.Element;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.storage.IslandSpotColumns;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Publishes a scene mutation only after the shared Sky transaction commits. */
final class DecorStorage {
    private final DatabasePool pool;
    private final String table;

    DecorStorage(DatabasePool pool, String table, String islands) {
        this.pool = pool;
        this.table = table;
        var initial = new SchemaMigration(1, "Island scene elements", List.of(
                "CREATE TABLE " + table + "(id VARCHAR(36) PRIMARY KEY,island_id VARCHAR(36) NOT NULL," + IslandSpotColumns.DDL
                        + ",action_type VARCHAR(16) NOT NULL,label VARCHAR(192) NOT NULL,skin VARCHAR(16) NOT NULL,"
                        + "target VARCHAR(64) NOT NULL DEFAULT '',"
                        + "FOREIGN KEY(island_id) REFERENCES " + islands + "(id) ON DELETE CASCADE)",
                "CREATE INDEX idx_sky_decor_island ON " + table + "(island_id)"));
        List<String> widen = switch (pool.dialect()) {
            case SQLITE -> List.of(); // SQLite ignores VARCHAR length.
            case MARIADB -> List.of("ALTER TABLE " + table + " MODIFY COLUMN label VARCHAR(256) NOT NULL");
            case POSTGRESQL -> List.of("ALTER TABLE " + table + " ALTER COLUMN label TYPE VARCHAR(256)");
        };
        pool.migrate("sky_decor", List.of(initial, new SchemaMigration(2, "Allow full editor labels", widen)));
    }

    void load(SqlSession s, Consumer<Element> sink) {
        s.forEachRow("SELECT id,island_id," + IslandSpotColumns.COLUMNS + ",action_type,label,skin,target FROM " + table,
                SqlSession.ParamBinder.NONE, row -> {
                    String label = row.getString(10);
                    var e = new Element(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)),
                            IslandSpotColumns.read(row, 3), Action.valueOf(row.getString(9)),
                            label, row.getString(11), row.getString(12), UUID.randomUUID());
                    sink.accept(e);
                });
    }

    void reset(SqlSession s, UUID island) {
        s.update("DELETE FROM " + table + " WHERE island_id=?", q -> q.setString(1, island.toString()));
    }

    CompletableFuture<Void> clear(UUID island, boolean guides, int expected) {
        return pool.writeVoidAsync(s -> {
            String filter = guides ? "action_type<>'TEXT'" : "action_type='TEXT'";
            int count = s.update("DELETE FROM " + table + " WHERE island_id=? AND " + filter,
                    q -> q.setString(1, island.toString()));
            if (count != expected) throw new SkyProblem("addons.stale");
        });
    }

    CompletableFuture<Void> commit(@Nullable Element old, @Nullable Element next) {
        UUID id = old == null ? Objects.requireNonNull(next).id() : old.id();
        if (old != null && next != null && (!id.equals(next.id()) || !old.island().equals(next.island()))) {
            throw new SkyProblem("addons.stale");
        }
        return pool.writeVoidAsync(s -> persist(s, id, old, next));
    }

    private void persist(SqlSession s, UUID id, @Nullable Element old, @Nullable Element next) {
        int written;
        if (old != null && next != null) {
            written = s.update("UPDATE " + table + " SET world_key=?,pos_x=?,pos_y=?,pos_z=?,yaw=?,pitch=?,"
                            + "action_type=?,label=?,skin=?,target=? WHERE id=? AND island_id=?", q ->
                    IslandSpotColumns.bind(q, next.spot(), 1).setString(7, next.action().name()).setString(8, next.label())
                            .setString(9, next.skin()).setString(10, next.target()).setString(11, id.toString())
                            .setString(12, old.island().toString()));
        } else if (old != null) {
            written = s.update("DELETE FROM " + table + " WHERE id=? AND island_id=?",
                    q -> q.setString(1, id.toString()).setString(2, old.island().toString()));
        } else {
            Element created = Objects.requireNonNull(next);
            written = s.update("INSERT INTO " + table + "(id,island_id," + IslandSpotColumns.COLUMNS
                            + ",action_type,label,skin,target) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", q ->
                    IslandSpotColumns.bind(q.setString(1, id.toString()).setString(2, created.island().toString()), created.spot(), 3)
                            .setString(9, created.action().name()).setString(10, created.label())
                            .setString(11, created.skin()).setString(12, created.target()));
        }
        if (written != 1) throw new SkyProblem("addons.stale");
    }
}
