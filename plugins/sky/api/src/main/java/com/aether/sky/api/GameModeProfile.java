package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.world.ChunkTemplate;
import com.aether.gameplay.economy.CurrencyId;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/** Supplies world definitions and starter templates for a single active game mode. */
@ThreadSafe
public interface GameModeProfile {
    /** Grid spacing, initial size, maximum size and vertical anchor shared across worlds. */
    @ThreadSafe
    record Grid(int spacing, int initial, int maximum, int baseY) {
        public Grid {
            if (initial < 1 || maximum < initial || spacing < maximum || spacing > 8192 || baseY < -2032 || baseY > 2031) {
                throw new IllegalArgumentException("Invalid game mode grid");
            }
        }
    }

    /** The world to create or bind for a profile dimension. */
    @ThreadSafe
    record Dimension(String name, World.Environment environment, Biome biome) {
        private static final Pattern DIM_PATTERN = Pattern.compile("[a-z0-9_-]{1,48}");

        public Dimension {
            if (name == null || !DIM_PATTERN.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid dimension name: " + name);
            }
            Objects.requireNonNull(environment, "environment");
            Objects.requireNonNull(biome, "biome");
        }
    }

    /** Localized display metadata and icon for a starter blueprint. */
    @ThreadSafe
    record Display(String titleKey, String descriptionKey, String icon) {
        public Display {
            Objects.requireNonNull(titleKey, "titleKey");
            Objects.requireNonNull(descriptionKey, "descriptionKey");
            Objects.requireNonNull(icon, "icon");
        }
    }

    /** Blueprint pricing and usage limits. Zero uses means unlimited. */
    @ThreadSafe
    record Pricing(long priceMinor, @Nullable CurrencyId currency, int maxUses) {
        public Pricing {
            if (priceMinor < 0L || maxUses < 0) {
                throw new IllegalArgumentException("Invalid blueprint pricing");
            }
        }
    }

    /** Island spawn relative to the structure anchor. Horizontal offsets are measured from block centers. */
    @ThreadSafe
    record Spawn(double x, double y, double z, float yaw, float pitch) {
        public Spawn {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch) || Math.abs(pitch) > 90) {
                throw new IllegalArgumentException("Invalid blueprint spawn");
            }
        }
    }

    /** Placement defaults shared by the active game mode and its custom templates. */
    @ThreadSafe
    record Placement(Spawn spawn, boolean detectBedrockAnchor, boolean clipStructuresToIslandBounds,
                     List<String> postPasteCommands, ItemSpec wand, boolean glassWalls) {
        public Placement {
            Objects.requireNonNull(spawn, "spawn");
            Objects.requireNonNull(wand, "wand");
            postPasteCommands = List.copyOf(postPasteCommands);
        }
    }

    /** Display, access and pricing information for a template pack. Zero uses means unlimited. */
    @ThreadSafe
    record Blueprint(String id, Display display, String permission, Pricing pricing,
                     Map<World.Environment, Biome> biomes, Placement placement) {
        private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9_-]{1,40}");

        public boolean unlocked(org.bukkit.entity.Player player) {
            return permission.isEmpty() || player.hasPermission(permission);
        }

        public Blueprint {
            biomes = Map.copyOf(biomes);
            Objects.requireNonNull(placement, "placement");
            Objects.requireNonNull(display, "display");
            Objects.requireNonNull(permission, "permission");
            Objects.requireNonNull(pricing, "pricing");
            if (id == null || !ID_PATTERN.matcher(id).matches()) {
                throw new IllegalArgumentException("Invalid blueprint: " + id);
            }
        }
    }

    String id();
    Grid grid();
    List<Dimension> dimensions();
    List<Blueprint> blueprints();
    CompletableFuture<ChunkTemplate> template(String blueprint, World.Environment dimension);
    /** Number of retained dimension templates evicted. Profiles that stream templates retain none. */
    default int clearTemplateCache() { return 0; }

    /** Supplies secondary dimensions for a player-authored overworld blueprint. */
    CompletableFuture<ChunkTemplate> customIslandTemplate(World.Environment dimension);
}
