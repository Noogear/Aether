package com.aether.sky.addon.warps;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.db.UncheckedSqlException;
import com.aether.core.exec.BackgroundIoExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class WarpSchemaTest {
    private static final String TABLE = "sky_warps";
    private static final String STARS = "sky_warp_favorites";

    private static UUID insert(SqlSession s, String island, String label) {
        var id = UUID.randomUUID();
        s.update("INSERT INTO sky_warps(id,island_id,world_key,pos_x,pos_y,pos_z,yaw,pitch,label,category,price,"
                        + "secret_hash,allow_ids,locked_until,promoted_until,revision,visits,created_at,label_key)"
                        + " VALUES(?,?,'world',0,80,0,0,0,?,'',0,'','',0,0,1,0,1,?)",
                p -> p.setString(1, id.toString()).setString(2, island).setString(3, label).setString(4, WarpNames.key(label)));
        return id;
    }

    @Test void initialSchemaIsIdempotentEnforcesPerIslandUniqueKeysAndCascades(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("warp-schema", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("warps.db"), "warps"), io)) {
            var db = WarpStoreTest.handle(pool);
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE sky_islands(id VARCHAR(36) PRIMARY KEY)"));
            WarpSchema.migrate(db, TABLE, STARS);
            WarpSchema.migrate(db, TABLE, STARS);
            String islandA = UUID.randomUUID().toString();
            String islandB = UUID.randomUUID().toString();
            UUID warpA = pool.writeTransaction(s -> {
                s.update("INSERT INTO sky_islands(id) VALUES(?),(?)", p -> p.setString(1, islandA).setString(2, islandB));
                UUID first = insert(s, islandA, "\u00c4rea");
                insert(s, islandB, "\u00e4rea");
                s.update("INSERT INTO sky_warp_favorites VALUES(?,?)", p ->
                        p.setString(1, UUID.randomUUID().toString()).setString(2, first.toString()));
                return first;
            });
            assertThrows(UncheckedSqlException.class, () -> pool.writeTransactionVoid(s -> insert(s, islandA, "\u00e4rea")));
            pool.writeTransactionVoid(s -> s.update("DELETE FROM sky_islands WHERE id=?", p -> p.setString(1, islandA)));
            assertEquals(0, pool.<Integer>read(s -> s.queryOne("SELECT COUNT(*) FROM sky_warp_favorites WHERE warp_id=?",
                    p -> p.setString(1, warpA.toString()), r -> r.getInt(1))));
            assertEquals(1, pool.<Integer>read(s -> s.queryOne("SELECT COUNT(*) FROM sky_warps WHERE island_id=?",
                    p -> p.setString(1, islandB), r -> r.getInt(1))));
        }
    }
}
