package com.aether.sky.api;

import com.aether.engine.world.ChunkTemplate;
import org.bukkit.World;
import org.bukkit.block.Biome;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Supplies world definitions and starter templates for a single active game mode. */
public interface GameModeProfile {
    /** Grid spacing, initial size, maximum size and vertical anchor shared across worlds. */
    record Grid(int spacing, int initial, int maximum, int baseY) {
        public Grid {
            if (initial < 1 || maximum < initial || spacing < maximum || spacing > 8192) {
                throw new IllegalArgumentException("Invalid game mode grid");
            }
        }
    }

    /** The world to create or bind for a profile dimension. */
    record Dimension(String name, World.Environment environment, Biome biome) {}

    /** Display, access and pricing information for a template pack. Zero uses means unlimited. */
    record Blueprint(String id, String title, String description, String permission, long priceMinor,
                     int maxUses, List<String> commands, Map<World.Environment, Biome> biomes) {
        public Blueprint {
            commands = List.copyOf(commands);
            biomes = Map.copyOf(biomes);
            if (!id.matches("[a-z0-9_-]{1,40}") || priceMinor < 0 || maxUses < 0) throw new IllegalArgumentException(id);
        }
    }

    String id();
    Grid grid();
    List<Dimension> dimensions();
    List<Blueprint> blueprints();
    CompletableFuture<ChunkTemplate> template(String blueprint, World.Environment dimension);

    default CompletableFuture<Void> afterPaste(Island island, World world) {
        return CompletableFuture.completedFuture(null);
    }
}
