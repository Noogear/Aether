package com.aether.pets.app.config;

import com.aether.core.config.YamlCodec;
import com.aether.core.db.DatabaseConfig;

import java.nio.file.Path;
import java.util.Objects;
import java.util.List;

/**
 * Immutable root configuration snapshot for {@code AetherPets}, decoded declaratively via {@link YamlCodec}.
 */
public record PetsConfig(
        String locale,
        DatabaseConfig database,
        PetsCoreConfig core,
        PetsRuntimeConfig runtime,
        PetsVisualConfig visual
) {
    /** Relative default SQLite database file path under the plugin data directory. */
    public static final String DEFAULT_DB_FILE = "data/pets.db";
    /** HikariCP pool and migration namespace for {@code AetherPets}. */
    public static final String DEFAULT_POOL_NAME = "aether-pets";

    public PetsConfig {
        Objects.requireNonNull(locale, "locale");
        Objects.requireNonNull(database, "database");
        tableNames(database.tables());
        Objects.requireNonNull(core, "core");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(visual, "visual");
    }

    /** Returns the declarative {@link YamlCodec} decoding {@code AetherPets}'s {@code config.yml}. */
    public static YamlCodec<PetsConfig> codec(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir");
        DatabaseConfig defaultDb = DatabaseConfig.sqlite(dataDir.resolve(DEFAULT_DB_FILE), DEFAULT_POOL_NAME);
        YamlCodec<DatabaseConfig> dbCodec = DatabaseConfig.codec(dataDir, DEFAULT_DB_FILE, DEFAULT_POOL_NAME);
        return YamlCodec.mapping("Expected YAML mapping for AetherPets config", r -> {
            r.allow("config-version");
            String locale = r.opt("locale", YamlCodec.NON_BLANK_STRING, "zh_CN");
            DatabaseConfig db = r.opt("database", dbCodec, defaultDb);
            PetsCoreConfig core = PetsCoreConfig.decodeSections(r);
            PetsRuntimeConfig runtime = PetsRuntimeConfig.decodeSections(r);
            PetsVisualConfig visual = PetsVisualConfig.decodeSections(r);
            r.warnUnknownKeys();
            return r.hasErrors() ? null : new PetsConfig(locale, db, core, runtime, visual);
        });
    }

    public static List<String> tableNames(java.util.Map<String, String> overrides) {
        if (!java.util.Set.of("users", "equipment", "operations").containsAll(overrides.keySet())) {
            throw new IllegalArgumentException("Unknown pet table key");
        }
        var names = List.of(overrides.getOrDefault("users", "aether_pet_profiles"),
                overrides.getOrDefault("equipment", "aether_pet_loadouts"),
                overrides.getOrDefault("operations", "aether_pet_transfers"));
        var unique = new java.util.HashSet<String>();
        for (String name : names) {
            DatabaseConfig.validateIdentifier(name);
            if (!unique.add(name.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalArgumentException("Duplicate pet table " + name);
            }
        }
        return names;
    }
}
