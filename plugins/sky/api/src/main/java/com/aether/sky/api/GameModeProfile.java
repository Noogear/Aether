package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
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

    /** Display, access and pricing information for a template pack. Zero uses means unlimited. */
    @ThreadSafe
    record Blueprint(String id, Display display, String permission, Pricing pricing,
                     List<String> commands, Map<World.Environment, Biome> biomes) {
        private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9_-]{1,40}");

        public Blueprint {
            commands = List.copyOf(commands);
            biomes = Map.copyOf(biomes);
            Objects.requireNonNull(display, "display");
            Objects.requireNonNull(permission, "permission");
            Objects.requireNonNull(pricing, "pricing");
            if (id == null || !ID_PATTERN.matcher(id).matches()) {
                throw new IllegalArgumentException("Invalid blueprint: " + id);
            }
        }

        public String title() { return display.titleKey(); }
        public String description() { return display.descriptionKey(); }
        public long priceMinor() { return pricing.priceMinor(); }
        public @Nullable CurrencyId currency() { return pricing.currency(); }
        public int maxUses() { return pricing.maxUses(); }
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
