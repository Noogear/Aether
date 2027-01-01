package com.aether.sky.app.snapshot;

import com.aether.core.spatial.PackedPos;
import com.aether.sky.api.IslandSpot;
import org.bukkit.World;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Validated column and home data passed from snapshot preparation to restoration. */
public final class SnapshotPlan {
    record Column(World world, long key, Path file) {
        int x() { return PackedPos.chunkX(key) << 4; }
        int z() { return PackedPos.chunkZ(key) << 4; }
    }

    final List<Column> columns;
    final Map<String, IslandSpot> homes;
    final String blueprint;
    final String dimensions;
    final String primary;
    final long captured;

    SnapshotPlan(List<Column> columns, Map<String, IslandSpot> homes, String blueprint, String dimensions, String primary, String name) {
        int dash = name.indexOf('-');
        captured = Long.parseLong(dash > 0 ? name.substring(0, dash) : name);
        this.columns = List.copyOf(columns);
        this.homes = Map.copyOf(homes);
        this.blueprint = blueprint;
        this.dimensions = dimensions;
        this.primary = primary;
    }
}
