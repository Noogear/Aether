package com.aether.sky.app.config;

import com.aether.sky.app.AetherSkyPlugin;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;

/** Validated server settings for the island runtime. */
public record SkyConfig(DatabaseConfig database, boolean preload, int snapshotCount, boolean chat, boolean weather,
                 int warmupTicks, Costs costs, boolean welcome) {
    /** Prices in minor units and cooldowns in seconds. */
    public record Costs(long resetMinor, long rescueMinor, int createCooldown, int resetCooldown) {}

    public static SkyConfig load(AetherSkyPlugin plugin) {
        if (!java.nio.file.Files.exists(plugin.getDataPath().resolve("config.yml"))) plugin.saveResource("config.yml", false);
        var yaml = YamlLoader.loadFile(plugin.getDataPath().resolve("config.yml"));
        var database = DatabaseConfig.fromYaml(yaml.section("database"), plugin.getDataPath(), "sky.db", "aether-sky-v3");
        var costs = new Costs(yaml.longValue("costs.reset-minor", 0), yaml.longValue("costs.rescue-minor", 0),
                yaml.intValue("cooldowns.create-seconds", 15), yaml.intValue("cooldowns.reset-seconds", 300));
        if (costs.resetMinor < 0 || costs.rescueMinor < 0 || costs.createCooldown < 0 || costs.resetCooldown < 0) {
            throw new IllegalArgumentException("Invalid costs or cooldowns");
        }
        return new SkyConfig(database, yaml.boolValue("preload-all", false), Math.clamp(yaml.intValue("snapshots", 5), 1, 100),
                yaml.boolValue("team-chat", true), yaml.boolValue("time-weather", true),
                Math.clamp(yaml.intValue("warmup-ticks", 0), 0, 1200), costs, yaml.boolValue("welcome", true));
    }
}
