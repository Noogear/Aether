package com.aether.sky.app.config;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSync;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.kernel.ComponentContext;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.engine.runtime.AetherPlugin;

import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Validated, hot-reloadable server settings decoded declaratively via {@link YamlCodec}. */
public record SkyConfig(
        DatabaseConfig database, String defaultLocale, CurrencyId currency,
        Costs costs, Teleport teleport, Limits limits, Storage storage,
        boolean crossIslandHoppers, boolean autoMigratePermissionParents,
        boolean chat, boolean weather, boolean welcome,
        boolean entitySnapshots, Integrations integrations
) {
    /** Prices in minor currency units and cooldowns in seconds. */
    public record Costs(long resetMinor, long rescueMinor, int createCooldown, int resetCooldown, int snapshotCooldown) {}

    /** Warmup ticks and fallback platform behavior for safe teleports. */
    public record Teleport(int warmupTicks, boolean platform) {}

    /** Per-island team, role, template, and invitation bounds. */
    public record Limits(int defaultMembers, int maxRoles, int maxTemplates, int inviteSeconds, int maxCoopDays) {}

    /** Cache, snapshot, backup, audit retention, and recycled-slot drain settings. */
    public record Storage(boolean preload, int hotCacheSize, int hotCacheMinutes, int snapshotCount,
                          int backupRetain, int auditRetentionDays, int drainBatch) {}

    /** Built-in soft integration toggles (BlueMap and external quest providers). */
    public record Integrations(boolean bluemap, String mapLayerId, String mapStroke, String mapFill,
                               double mapOpacity, String mapLocale, boolean hidePrivate, boolean showWarps,
                               boolean quests) {}

    private record RawCosts(long resetMinor, long rescueMinor) {}
    private record RawCooldowns(int createSeconds, int resetSeconds, int snapshotSeconds) {}
    private record RawFeatures(boolean teamChat, boolean timeWeather, boolean welcome, boolean entitySnapshots) {}

    private static final Pattern HEX_COLOR = Pattern.compile("#?[0-9a-fA-F]{6}");
    private static final YamlCodec<String> HEX_CODEC = YamlCodec.STRING.validate(
            s -> HEX_COLOR.matcher(s).matches(), "Expected #RRGGBB hex color");
    private static final YamlCodec<CurrencyId> CURRENCY_CODEC = YamlCodec.NON_BLANK_STRING.flatMap((raw, node, diag) -> {
        try {
            return CurrencyId.of(raw);
        } catch (IllegalArgumentException ex) {
            diag.error(node.span(), node.path(), "Invalid currency id: " + raw);
            return null;
        }
    });
    private static final YamlCodec<String> LOCALE_CODEC = YamlCodec.mapping(
            "Expected locale mapping", r -> r.opt("default", YamlCodec.NON_BLANK_STRING, "zh_cn"));
    private static final YamlCodec<CurrencyId> ECONOMY_CODEC = YamlCodec.mapping(
            "Expected economy mapping", r -> r.opt("currency", CURRENCY_CODEC, CurrencyId.of("coins")));
    private static final YamlCodec<RawCosts> COSTS_CODEC = YamlCodec.record(
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("reset-minor", 0L),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("rescue-minor", 0L),
            RawCosts::new);
    private static final YamlCodec<RawCooldowns> COOLDOWNS_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 86_400).optional("create-seconds", 15),
            YamlCodec.intRange(0, 86_400).optional("reset-seconds", 300),
            YamlCodec.intRange(0, 86_400).optional("snapshot-seconds", 300),
            RawCooldowns::new);
    private static final YamlCodec<Teleport> TELEPORT_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 1200).optional("warmup-ticks", 0),
            YamlCodec.BOOL.optional("platform", true),
            Teleport::new);
    private static final YamlCodec<Limits> LIMITS_CODEC = YamlCodec.record(
            YamlCodec.intRange(1, 256).optional("default-members", 4),
            YamlCodec.intRange(3, 64).optional("max-roles", 16),
            YamlCodec.intRange(1, 128).optional("max-templates", 16),
            YamlCodec.intRange(15, 3600).optional("invite-seconds", 300),
            YamlCodec.intRange(1, 365).optional("max-coop-days", 30),
            Limits::new);
    private static final YamlCodec<Storage> STORAGE_CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("preload-all", false),
            YamlCodec.intRange(128, 200_000).optional("hot-cache-size", 4096),
            YamlCodec.intRange(1, 1440).optional("hot-cache-minutes", 15),
            YamlCodec.intRange(1, 100).optional("snapshots", 5),
            YamlCodec.intRange(1, 200).optional("backup-retain", 10),
            YamlCodec.intRange(1, 3650).optional("audit-retention-days", 90),
            YamlCodec.intRange(1, 64).optional("drain-batch", 4),
            Storage::new);
    private static final YamlCodec<Boolean> PROTECTION_CODEC = YamlCodec.mapping(
            "Expected protection mapping", r -> r.opt("cross-island-hoppers", YamlCodec.BOOL, false));
    private static final YamlCodec<Boolean> PERMISSIONS_CODEC = YamlCodec.mapping(
            "Expected permissions mapping", r -> r.opt("auto-migrate-parents", YamlCodec.BOOL, false));
    private static final YamlCodec<RawFeatures> FEATURES_CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("team-chat", true),
            YamlCodec.BOOL.optional("time-weather", true),
            YamlCodec.BOOL.optional("welcome", true),
            YamlCodec.BOOL.optional("entity-snapshots", true),
            RawFeatures::new);
    private static final YamlCodec<Integrations> INTEGRATIONS_CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("bluemap", true),
            YamlCodec.NON_BLANK_STRING.optional("bluemap-layer-id", "aethersky-islands"),
            HEX_CODEC.optional("bluemap-stroke", "#38BDF8"),
            HEX_CODEC.optional("bluemap-fill", "#0EA5E9"),
            YamlCodec.doubleRange(0.0, 1.0).optional("bluemap-opacity", 0.16),
            YamlCodec.NON_BLANK_STRING.optional("bluemap-locale", "zh_cn"),
            YamlCodec.BOOL.optional("bluemap-hide-private", false),
            YamlCodec.BOOL.optional("bluemap-show-warps", true),
            YamlCodec.BOOL.optional("quests", true),
            Integrations::new);

    public static ConfigHandle<SkyConfig> createHandle(
            AetherPlugin plugin, ComponentContext context, Consumer<SkyConfig> onCommit
    ) {
        Path dataPath = plugin.getDataPath();
        YamlCodec<DatabaseConfig> dbCodec = DatabaseConfig.codec(dataPath, "sky.db", "aether-sky-v3");
        YamlCodec<SkyConfig> rootCodec = YamlCodec.mapping("Expected config mapping", r -> {
            DatabaseConfig db = r.opt("database", dbCodec, DatabaseConfig.sqlite(dataPath.resolve("sky.db"), "aether-sky-v3"));
            String loc = r.opt("locale", LOCALE_CODEC, "zh_cn");
            CurrencyId econ = r.opt("economy", ECONOMY_CODEC, CurrencyId.of("coins"));
            RawCosts rc = r.opt("costs", COSTS_CODEC, new RawCosts(0L, 0L));
            RawCooldowns cd = r.opt("cooldowns", COOLDOWNS_CODEC, new RawCooldowns(15, 300, 300));
            Teleport tp = r.opt("teleport", TELEPORT_CODEC, new Teleport(0, true));
            Limits lim = r.opt("limits", LIMITS_CODEC, new Limits(4, 16, 16, 300, 30));
            Storage st = r.opt("storage", STORAGE_CODEC, new Storage(false, 4096, 15, 5, 10, 90, 4));
            boolean crossIslandHoppers = r.opt("protection", PROTECTION_CODEC, false);
            boolean autoMigrateParents = r.opt("permissions", PERMISSIONS_CODEC, false);
            RawFeatures feat = r.opt("features", FEATURES_CODEC, new RawFeatures(true, true, true, true));
            Integrations ints = r.opt("integrations", INTEGRATIONS_CODEC,
                    new Integrations(true, "aethersky-islands", "#38BDF8", "#0EA5E9", 0.16, "zh_cn", false, true, true));
            Costs costs = new Costs(rc.resetMinor, rc.rescueMinor, cd.createSeconds, cd.resetSeconds, cd.snapshotSeconds);
            return new SkyConfig(db, loc, econ, costs, tp, lim, st,
                    crossIslandHoppers, autoMigrateParents,
                    feat.teamChat, feat.timeWeather, feat.welcome, feat.entitySnapshots, ints);
        });
        ConfigHandle<SkyConfig> handle = ConfigHandle.ofCodec("sky-config", dataPath.resolve("config.yml"), rootCodec)
                .defaultResource(() -> plugin.getResource("config.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .interpolator(ConfigInterpolator.ENV)
                .validateReload((previous, next) -> {
                    if (!previous.database.equals(next.database) || previous.crossIslandHoppers != next.crossIslandHoppers
                            || previous.storage.preload != next.storage.preload || previous.storage.hotCacheSize != next.storage.hotCacheSize
                            || previous.storage.hotCacheMinutes != next.storage.hotCacheMinutes || !previous.currency.equals(next.currency)) {
                        throw new IllegalArgumentException("Database, cache, currency and cross-island hopper changes require restart");
                    }
                })
                .onCommit(onCommit)
                .build();
        context.registerReloadable(handle);
        return handle;
    }

    public boolean preload() { return storage.preload(); }
    public int snapshotCount() { return storage.snapshotCount(); }
    public int warmupTicks() { return teleport.warmupTicks(); }
}
