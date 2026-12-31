package com.aether.sky.api;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.YamlItemParser;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.GameModeProfile.Dimension;
import com.aether.sky.api.GameModeProfile.Display;
import com.aether.sky.api.GameModeProfile.Grid;
import com.aether.sky.api.GameModeProfile.Placement;
import com.aether.sky.api.GameModeProfile.Pricing;
import com.aether.sky.api.GameModeProfile.Spawn;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Shared declarative {@link YamlCodec} builders for {@link GameModeProfile} configuration sections
 * ({@link Grid}, {@link Dimension}, {@link Spawn}, {@link Placement}, and {@link Blueprint}).
 */
@ThreadSafe
public final class GameModeProfileCodecs {

    /** Standard island grid defaults shared across AetherSky game-mode profiles. */
    public static final Grid DEFAULT_GRID = new Grid(32, 3, 25, 80);

    /** Standard blueprint selection wand item shared across AetherSky game-mode profiles. */
    public static final ItemSpec DEFAULT_WAND = ItemSpec.fromToken("BLAZE_ROD");

    /** Parsed world declaration before the server's biome registry is available. */
    public record DimensionFields(String name, World.Environment environment, String biome) {}

    /** Decoded blueprint metadata before binding to a profile ID and dimension biome map. */
    @ThreadSafe
    public record BlueprintFields(
            String titleKey,
            String descriptionKey,
            String icon,
            long priceMinor,
            String currency,
            Placement placement
    ) {
        public BlueprintFields {
            Objects.requireNonNull(titleKey, "titleKey");
            Objects.requireNonNull(descriptionKey, "descriptionKey");
            Objects.requireNonNull(icon, "icon");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(placement, "placement");
        }
    }

    /** Codec for {@link Grid} ({@code spacing}, {@code initial}, {@code maximum}, {@code base-y}). */
    public static final YamlCodec<Grid> GRID_CODEC = YamlCodec.record(
            YamlCodec.intRange(4, 8192).optional("spacing", DEFAULT_GRID.spacing()),
            YamlCodec.intRange(1, 255).optional("initial", DEFAULT_GRID.initial()),
            YamlCodec.intRange(1, 255).optional("maximum", DEFAULT_GRID.maximum()),
            YamlCodec.intRange(-2032, 2031).optional("base-y", DEFAULT_GRID.baseY()),
            Grid::new
    );

    /** The single schema for world declarations, also usable before binding biome keys. */
    public static final YamlCodec<DimensionFields> DIMENSION_FIELDS = YamlCodec.record(
            YamlCodec.NON_BLANK_STRING.required("name"),
            YamlCodec.enumOf(World.Environment.class).required("environment"),
            YamlCodec.NON_BLANK_STRING.optional("biome", "plains"),
            DimensionFields::new
    );

    /** Binds a parsed dimension against the active biome registry. */
    public static final YamlCodec<Dimension> DIMENSION_CODEC = DIMENSION_FIELDS.flatMap(GameModeProfileCodecs::resolveDimension);

    private GameModeProfileCodecs() {}

    /** Builds a default {@link Placement} using the supplied spawn and bedrock-anchor detection flag. */
    public static Placement defaultPlacement(Spawn defaultSpawn, boolean defaultDetectBedrockAnchor) {
        Objects.requireNonNull(defaultSpawn, "defaultSpawn");
        return new Placement(defaultSpawn, defaultDetectBedrockAnchor, false, List.of(), DEFAULT_WAND, true);
    }

    /** Builds a {@link Spawn} codec falling back to {@code defaultSpawn} coordinates and angles. */
    public static YamlCodec<Spawn> spawnCodec(Spawn defaultSpawn) {
        Objects.requireNonNull(defaultSpawn, "defaultSpawn");
        return YamlCodec.record(
                YamlCodec.doubleRange(-4096, 4096).optional("offset-x", defaultSpawn.x()),
                YamlCodec.doubleRange(-4096, 4096).optional("offset-y", defaultSpawn.y()),
                YamlCodec.doubleRange(-4096, 4096).optional("offset-z", defaultSpawn.z()),
                YamlCodec.floatRange(-360, 360).optional("yaw", defaultSpawn.yaw()),
                YamlCodec.floatRange(-90, 90).optional("pitch", defaultSpawn.pitch()),
                Spawn::new
        );
    }

    /** Builds a {@link Placement} codec parameterized by default spawn and bedrock-anchor detection. */
    public static YamlCodec<Placement> placementCodec(Spawn defaultSpawn, boolean defaultDetectBedrockAnchor) {
        Objects.requireNonNull(defaultSpawn, "defaultSpawn");
        return YamlCodec.record(
                spawnCodec(defaultSpawn).optional("spawn", defaultSpawn),
                YamlCodec.BOOL.optional("detect-bedrock-anchor", defaultDetectBedrockAnchor),
                YamlCodec.BOOL.optional("clip-structures-to-island-bounds", false),
                YamlCodec.listOf(YamlCodec.NON_BLANK_STRING).optional("post-paste-commands", List.of()),
                YamlItemParser.codec().optional("wand", DEFAULT_WAND),
                YamlCodec.BOOL.optional("glass-walls", true),
                Placement::new
        );
    }

    /** Builds a {@link BlueprintFields} codec using the provided localization keys and placement defaults. */
    public static YamlCodec<BlueprintFields> blueprintFieldsCodec(
            String defaultTitleKey,
            String defaultDescriptionKey,
            Placement defaultPlacement
    ) {
        Objects.requireNonNull(defaultTitleKey, "defaultTitleKey");
        Objects.requireNonNull(defaultDescriptionKey, "defaultDescriptionKey");
        Objects.requireNonNull(defaultPlacement, "defaultPlacement");
        YamlCodec<Placement> placementCodec = placementCodec(
                defaultPlacement.spawn(), defaultPlacement.detectBedrockAnchor()
        );
        return YamlCodec.record(
                YamlCodec.NON_BLANK_STRING.optional("title-key", defaultTitleKey),
                YamlCodec.NON_BLANK_STRING.optional("description-key", defaultDescriptionKey),
                YamlCodec.NON_BLANK_STRING.optional("icon", "GRASS_BLOCK"),
                YamlCodec.longRange(0L, Long.MAX_VALUE).optional("price-minor", 0L),
                YamlCodec.STRING.optional("currency", "coins"),
                placementCodec.optional("placement", defaultPlacement),
                BlueprintFields::new
        );
    }

    /** Compiles decoded {@link BlueprintFields} and {@code dimensions} into a {@link Blueprint}. */
    public static Blueprint compileBlueprint(String id, BlueprintFields raw, List<Dimension> dimensions) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(dimensions, "dimensions");
        Map<World.Environment, Biome> biomes = new LinkedHashMap<>();
        for (Dimension d : dimensions) {
            biomes.put(d.environment(), d.biome());
        }
        String cur = raw.currency().strip();
        return new Blueprint(
                id,
                new Display(raw.titleKey(), raw.descriptionKey(), raw.icon()),
                "",
                new Pricing(raw.priceMinor(), cur.isEmpty() ? null : CurrencyId.of(cur), 0),
                biomes,
                raw.placement()
        );
    }

    /** Resolves an already validated world declaration, preserving the location of its original node. */
    private static @Nullable Dimension resolveDimension(DimensionFields rd, YamlNode node, ConfigDiagnostics diag) {
        String raw = rd.biome.toLowerCase(Locale.ROOT);
        NamespacedKey key = raw.contains(":") ? NamespacedKey.fromString(raw) : NamespacedKey.minecraft(raw);
        var reg = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
        Biome biome = key == null ? null : reg.get(key);
        if (biome == null) {
            diag.error(node.span(), node.path(), "Unknown biome: " + rd.biome);
            return null;
        }
        return new Dimension(rd.name, rd.environment, biome);
    }
}
