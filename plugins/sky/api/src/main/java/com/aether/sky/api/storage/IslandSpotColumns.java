package com.aether.sky.api.storage;

import com.aether.core.db.SqlParams;
import com.aether.core.db.SqlRow;
import com.aether.sky.api.IslandSpot;

/** Internal six-column location format shared by Sky extensions. */
public final class IslandSpotColumns {
    public static final String COLUMNS = "world_key,pos_x,pos_y,pos_z,yaw,pitch";
    public static final String DDL = "world_key VARCHAR(128) NOT NULL,pos_x DOUBLE PRECISION NOT NULL,"
            + "pos_y DOUBLE PRECISION NOT NULL,pos_z DOUBLE PRECISION NOT NULL,yaw REAL NOT NULL,pitch REAL NOT NULL";

    private IslandSpotColumns() {}

    public static IslandSpot read(SqlRow row, int start) {
        return new IslandSpot(row.getString(start), row.getDouble(start + 1), row.getDouble(start + 2),
                row.getDouble(start + 3), (float) row.getDouble(start + 4), (float) row.getDouble(start + 5));
    }

    public static SqlParams bind(SqlParams p, IslandSpot s, int start) {
        return p.setString(start, s.world()).setDouble(start + 1, s.x()).setDouble(start + 2, s.y())
                .setDouble(start + 3, s.z()).setDouble(start + 4, s.yaw()).setDouble(start + 5, s.pitch());
    }
}
