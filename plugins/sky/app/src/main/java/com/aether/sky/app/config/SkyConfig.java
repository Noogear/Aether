package com.aether.sky.app.config;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSync;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.kernel.ComponentContext;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.app.island.PermissionTemplate;

import java.nio.file.Path;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.gameplay.teleport.SafeTeleportService.Platform;
import org.bukkit.World;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import java.util.HashSet;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Validated, hot-reloadable server settings decoded declaratively via {@link YamlCodec}. */
public record SkyConfig(
        DatabaseConfig database, Economy economy,
        Costs costs, Teleport teleport, Limits limits, Storage storage,
        boolean crossIslandHoppers,
        Features features, Integrations integrations, Commands commands, Feedback feedback, Retention retention, IslandWorlds worlds, IslandEffects effects
) {
    /** Both command trees are registered at startup with a single collision check. */
    public record Commands(String player, List<String> playerAliases, String admin, List<String> adminAliases) {
        static final Commands DEFAULT = new Commands("is", List.of("island", "skyblock"), "asky", List.of("aethersky", "as"));

        public Commands {
            playerAliases = List.copyOf(playerAliases);
            adminAliases = List.copyOf(adminAliases);
            var names = new HashSet<String>();
            for (var group : List.of(List.of(player, admin), playerAliases, adminAliases)) {
                for (String label : group) {
                    if (!label.matches("[a-z0-9_-]{1,32}") || !names.add(label)) {
                        throw new IllegalArgumentException("Invalid or duplicate command label " + label);
                    }
                }
            }
        }
    }

    private static final YamlCodec<Commands> COMMANDS_CODEC = YamlCodec.record(
            YamlCodec.NON_BLANK_STRING.optional("player", Commands.DEFAULT.player),
            YamlCodec.STRING_LIST.optional("player-aliases", Commands.DEFAULT.playerAliases),
            YamlCodec.NON_BLANK_STRING.optional("admin", Commands.DEFAULT.admin),
            YamlCodec.STRING_LIST.optional("admin-aliases", Commands.DEFAULT.adminAliases),
            Commands::new);

    /** Core island fees only. Transfers and addon purchases retain their own ledger contracts. */
    public record Economy(CurrencyId currency, boolean enabled, boolean failClosed) {
        static final Economy DEFAULT = new Economy(CurrencyId.of("coins"), true, true);

        public long preview(long amount, boolean ledgerAvailable) {
            if (amount < 0) throw new IllegalArgumentException("Negative fee");
            return enabled && (ledgerAvailable || failClosed) ? amount : 0;
        }
    }

    /** Prices in minor currency units and cooldowns in seconds. */
    public record Costs(long createIslandMinor, long createHomeMinor, long resetMinor, long rescueMinor,
                        int createCooldown, int resetCooldown, int snapshotCooldown) {
        public long blueprint(long base, boolean reset) {
            return Math.addExact(base, reset ? resetMinor : createIslandMinor);
        }
    }

    /** Warmup ticks and fallback platform behavior for safe teleports. */
    public record Teleport(int warmupTicks, boolean platform, int searchRadius, boolean respawnOnIsland,
                           boolean respectBed, Rescue rescue, Restrictions restrictions, Landing landing) {
        static final Teleport DEFAULT = new Teleport(0, true, 16, true, true, Rescue.DEFAULT, Restrictions.DEFAULT, Landing.DEFAULT);

        public SafeTeleportService.Options options(World.Environment dimension, boolean warmup, boolean bypass) {
            double threshold = warmup && !bypass && restrictions.preventFallingTeleport ? restrictions.threshold : 0;
            return new SafeTeleportService.Options(searchRadius, landing.verticalRadius, warmup ? warmupTicks : 0,
                    platform ? landing.material(dimension) : null, landing.cancelOnMove, landing.cancelOnDamage, threshold);
        }
    }

    /** Per-dimension platform blocks and cancellation controls. */
    public record Landing(int verticalRadius, boolean cancelOnMove, boolean cancelOnDamage,
                          Platform normal, Platform nether, Platform end) {
        static final Landing DEFAULT = new Landing(32, true, true, Platform.GLASS, Platform.NETHERRACK, Platform.END_STONE);

        Platform material(World.Environment dimension) {
            return switch (dimension) {
                case NETHER -> nether;
                case THE_END -> end;
                default -> normal;
            };
        }
    }

    /** Destination preference, with server spawn as the final safe fallback. */
    public enum RescueMode { CURRENT_OR_OWN, OWN_ISLAND, CURRENT_ISLAND, SPAWN }

    /** A missing Y value uses each world's minimum height minus two. */
    public record Rescue(boolean enabled, int y, RescueMode mode, boolean membersOnly, double damage) {
        static final Rescue DEFAULT = new Rescue(true, Integer.MIN_VALUE, RescueMode.CURRENT_OR_OWN, false, 0);

        public int threshold(int fallback) { return y == Integer.MIN_VALUE ? fallback : y; }

        public @Nullable UUID destination(@Nullable UUID current, @Nullable UUID own) {
            UUID eligible = membersOnly && !java.util.Objects.equals(current, own) ? null : current;
            return switch (mode) {
                case CURRENT_OR_OWN -> eligible == null ? own : eligible;
                case OWN_ISLAND -> own;
                case CURRENT_ISLAND -> eligible;
                case SPAWN -> null;
            };
        }
    }

    /** Command restrictions for visitors and falling players. */
    public record Restrictions(boolean preventFallingTeleport, double threshold, java.util.Set<String> falling,
                               java.util.Set<String> visitors) {
        static final Restrictions DEFAULT = new Restrictions(false, 3.0, java.util.Set.of(), java.util.Set.of());

        static java.util.Set<String> labels(List<String> names) {
            return names.stream().map(Restrictions::label).collect(java.util.stream.Collectors.toUnmodifiableSet());
        }

        public static String label(String command) {
            String text = command.strip().toLowerCase(java.util.Locale.ROOT);
            int end = text.indexOf(' ');
            String root = end < 0 ? text : text.substring(0, end);
            return root.substring(Math.max(root.startsWith("/") ? 1 : 0, root.lastIndexOf(':') + 1));
        }
    }

    /** HUD delivery for island entry and departure. */
    public enum Notice { NONE, CHAT, ACTION_BAR, TITLE }

    /** Display preferences shared by the protection HUD and island presence tracker. */
    public record Feedback(Notice enter, Notice leave, int fadeIn, int stay, int fadeOut, int denyCooldown,
                           String border, int warningDistance, int warningTime) {
        static final Feedback DEFAULT = new Feedback(Notice.TITLE, Notice.NONE, 500, 3500, 1000, 900, "blue", 2, 5);
    }

    /** Per-island team, template, and invitation bounds. */
    public record Limits(int defaultMembers, int maxTemplates, int inviteSeconds, int maxCoopDays,
                         String defaultAdminRoleName, boolean teleportOnAccept, CoopPolicy coop) {}

    /** Defaults applied to new grants. Individual islands may override each option. */
    public record CoopPolicy(boolean ownerOffline, boolean teamOffline, boolean notifyOnExpire) {
        static final CoopPolicy DEFAULT = new CoopPolicy(false, false, true);
        private static final String OWNER = "owner";
        private static final String TEAM = "team";
        private static final String NOTIFY = "notify";
        public static final List<String> OPTIONS = List.of(OWNER, TEAM, NOTIFY);

        public static String metadataKey(String option) { return "coop." + option; }

        public CoopPolicy resolve(java.util.Map<String, String> meta) {
            return new CoopPolicy(value(meta, OWNER, ownerOffline), value(meta, TEAM, teamOffline),
                    value(meta, NOTIFY, notifyOnExpire));
        }

        private static boolean value(java.util.Map<String, String> meta, String key, boolean fallback) {
            String setting = meta.get(metadataKey(key));
            return setting == null ? fallback : Boolean.parseBoolean(setting);
        }
    }

    /** Zero disables the respective destructive job. */
    public record Retention(int inactiveDays, int deletedDays) {
        static final Retention OFF = new Retention(0, 0);
    }
    private static final YamlCodec<Retention> RETENTION = YamlCodec.record(
            YamlCodec.intRange(0, 36500).optional("auto-purge-inactive-days", 0),
            YamlCodec.intRange(0, 36500).optional("soft-delete-retention-days", 0), Retention::new);

    /** Cache, snapshot, backup, audit retention, and recycled-slot drain settings. */
    public record Storage(boolean preload, int hotCacheSize, int hotCacheMinutes, int snapshotCount,
                          int backupRetain, int auditRetentionDays, int drainBatch, int autoBackupMinutes) {}

    /** Built-in soft integration toggles (BlueMap and external quest providers). */
    public record Integrations(boolean bluemap, String mapLayerId, String mapStroke, String mapFill,
                               double mapOpacity, boolean hidePrivate, boolean showWarps,
                               boolean quests, MapLabels labels) {}

    /** Shared labels and shape style for the world map. */
    public record MapLabels(String layer, String titled, String untitled, boolean extrude) {
        public static final MapLabels DEFAULT = new MapLabels("", "{island} ({owner})", "{owner}", false);

        public String format(String island, String owner) {
            String template = island.isBlank() ? untitled : titled;
            return template.replace("{owner}", owner).replace("{island}", island);
        }
    }

    private record RawCosts(long createIslandMinor, long createHomeMinor, long resetMinor, long rescueMinor) {}
    private record RawCooldowns(int createSeconds, int resetSeconds, int snapshotSeconds) {}
    /** Player-facing options and absolute time locks within a Minecraft day. */
    public record Features(boolean chat, boolean includeCoopInTeamChat, boolean weather, boolean welcome, boolean entitySnapshots,
                           int timeLockDayTicks, int timeLockNightTicks) {}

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
    private static final YamlCodec<Economy> ECONOMY_CODEC = YamlCodec.record(
            CURRENCY_CODEC.optional("currency", Economy.DEFAULT.currency),
            YamlCodec.BOOL.optional("enabled", true),
            YamlCodec.BOOL.optional("fail-closed", true), Economy::new);
    private static final YamlCodec<RawCosts> COSTS_CODEC = YamlCodec.record(
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("create-island-minor", 0L),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("create-home-minor", 0L),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("reset-minor", 0L),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("rescue-minor", 0L),
            RawCosts::new);
    private static final YamlCodec<RawCooldowns> COOLDOWNS_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 86_400).optional("create-seconds", 15),
            YamlCodec.intRange(0, 86_400).optional("reset-seconds", 300),
            YamlCodec.intRange(0, 86_400).optional("snapshot-seconds", 300),
            RawCooldowns::new);
    private static final YamlCodec<Landing> LANDING_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 32).optional("search-radius-y", 32),
            YamlCodec.BOOL.optional("cancel-on-move", true),
            YamlCodec.BOOL.optional("cancel-on-damage", true),
            YamlCodec.enumOf(Platform.class).optional("normal", Platform.GLASS),
            YamlCodec.enumOf(Platform.class).optional("nether", Platform.NETHERRACK),
            YamlCodec.enumOf(Platform.class).optional("end", Platform.END_STONE),
            Landing::new);

    static final YamlCodec<Teleport> TELEPORT_CODEC = YamlCodec.mapping("Expected teleport settings", r -> {
        var rescue = new Rescue(
                r.opt("void-teleport-enabled", YamlCodec.BOOL, true),
                r.opt("void-teleport-y", YamlCodec.intRange(-2048, 2048), Integer.MIN_VALUE),
                r.opt("void-rescue-mode", YamlCodec.enumOf(RescueMode.class), RescueMode.CURRENT_OR_OWN),
                r.opt("void-rescue-members-only", YamlCodec.BOOL, false),
                r.opt("void-rescue-damage", YamlCodec.doubleRange(0, 2048), 0.0));
        var restrictions = new Restrictions(
                r.opt("prevent-teleport-when-falling", YamlCodec.BOOL, false),
                r.opt("falling-threshold", YamlCodec.doubleRange(0.1, 2048), 3.0),
                Restrictions.labels(r.opt("falling-blocked-commands", YamlCodec.STRING_LIST, List.of())),
                Restrictions.labels(r.opt("visitor-blocked-commands", YamlCodec.STRING_LIST, List.of())));
        return new Teleport(r.opt("warmup-ticks", YamlCodec.intRange(0, 1200), 0),
                r.opt("platform", YamlCodec.BOOL, true),
                r.opt("search-radius-xz", YamlCodec.intRange(0, 32), 16),
                r.opt("teleport-on-respawn-to-island", YamlCodec.BOOL, true),
                r.opt("respect-bed-and-anchor-respawn", YamlCodec.BOOL, true), rescue, restrictions,
                r.opt("landing", LANDING_CODEC, Landing.DEFAULT));
    });

    static final YamlCodec<Feedback> FEEDBACK_CODEC = YamlCodec.record(
            YamlCodec.enumOf(Notice.class).optional("enter", Notice.TITLE),
            YamlCodec.enumOf(Notice.class).optional("leave", Notice.NONE),
            YamlCodec.intRange(0, 60000).optional("fade-in-ms", 500),
            YamlCodec.intRange(1, 60000).optional("stay-ms", 3500),
            YamlCodec.intRange(0, 60000).optional("fade-out-ms", 1000),
            YamlCodec.intRange(0, 60000).optional("deny-notice-cooldown-ms", 900),
            YamlCodec.STRING.validate(s -> List.of("blue", "green", "red", "off").contains(s), "Invalid border")
                    .optional("default-border-color", "blue"),
            YamlCodec.intRange(0, 256).optional("border-warning-distance", 2),
            YamlCodec.intRange(0, 3600).optional("border-warning-time", 5),
            Feedback::new);

    private static final YamlCodec<Limits> LIMITS_CODEC = YamlCodec.record(
            YamlCodec.intRange(1, 256).optional("default-members", 4),
            YamlCodec.intRange(3, PermissionTemplate.MAX_COUNT).optional("max-templates", 16),
            YamlCodec.intRange(15, 3600).optional("invite-seconds", 300),
            YamlCodec.intRange(1, 365).optional("max-coop-days", 30),
            YamlCodec.NON_BLANK_STRING.optional("default-admin-role-name", "manager"),
            YamlCodec.BOOL.optional("teleport-on-accept", true),
            YamlCodec.record(
                    YamlCodec.BOOL.optional("revoke-on-owner-offline", false),
                    YamlCodec.BOOL.optional("revoke-on-all-members-offline", false),
                    YamlCodec.BOOL.optional("notify-on-expire", true),
                    CoopPolicy::new).optional("coop", CoopPolicy.DEFAULT),
            Limits::new);
    private static final YamlCodec<Storage> STORAGE_CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("preload-all", false),
            YamlCodec.intRange(128, 200_000).optional("hot-cache-size", 4096),
            YamlCodec.intRange(1, 1440).optional("hot-cache-minutes", 15),
            YamlCodec.intRange(1, 100).optional("snapshots", 5),
            YamlCodec.intRange(1, 200).optional("backup-retain", 10),
            YamlCodec.intRange(1, 3650).optional("audit-retention-days", 90),
            YamlCodec.intRange(1, 64).optional("drain-batch", 4),
            YamlCodec.intRange(0, 525600).optional("auto-backup-interval-minutes", 0),
            Storage::new);
    private static final YamlCodec<Boolean> PROTECTION_CODEC = YamlCodec.mapping(
            "Expected protection mapping", r -> r.opt("cross-island-hoppers", YamlCodec.BOOL, false));
    private static final YamlCodec<Features> FEATURES_CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("team-chat", true),
            YamlCodec.BOOL.optional("include-coop-in-team-chat", false),
            YamlCodec.BOOL.optional("time-weather", true),
            YamlCodec.BOOL.optional("welcome", true),
            YamlCodec.BOOL.optional("entity-snapshots", true),
            YamlCodec.intRange(0, 23999).optional("time-lock-day-ticks", 6000),
            YamlCodec.intRange(0, 23999).optional("time-lock-night-ticks", 18000),
            Features::new);
    private static final YamlCodec<Integrations> INTEGRATIONS_CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("bluemap", true),
            YamlCodec.NON_BLANK_STRING.optional("bluemap-layer-id", "aethersky-islands"),
            HEX_CODEC.optional("bluemap-stroke", "#38BDF8"),
            HEX_CODEC.optional("bluemap-fill", "#0EA5E9"),
            YamlCodec.doubleRange(0.0, 1.0).optional("bluemap-opacity", 0.16),
            YamlCodec.BOOL.optional("bluemap-hide-private", false),
            YamlCodec.BOOL.optional("bluemap-show-warps", true),
            YamlCodec.BOOL.optional("quests", true),
            YamlCodec.record(
                    YamlCodec.STRING.optional("marker-set-label", ""),
                    YamlCodec.NON_BLANK_STRING.optional("label-template", MapLabels.DEFAULT.titled),
                    YamlCodec.NON_BLANK_STRING.optional("untitled-template", MapLabels.DEFAULT.untitled),
                    YamlCodec.BOOL.optional("extrude", false),
                    MapLabels::new).optional("map-markers", MapLabels.DEFAULT),
            Integrations::new);

    static YamlCodec<SkyConfig> codec(Path dataPath) {
        YamlCodec<DatabaseConfig> dbCodec = DatabaseConfig.codec(dataPath, "sky.db", "aether-sky");
        return YamlCodec.mapping("Expected config mapping", r -> {
            DatabaseConfig db = r.opt("database", dbCodec, DatabaseConfig.sqlite(dataPath.resolve("sky.db"), "aether-sky"));
            Economy econ = r.opt("economy", ECONOMY_CODEC, Economy.DEFAULT);
            RawCosts rc = r.opt("costs", COSTS_CODEC, new RawCosts(0L, 0L, 0L, 0L));
            RawCooldowns cd = r.opt("cooldowns", COOLDOWNS_CODEC, new RawCooldowns(15, 300, 300));
            Teleport tp = r.opt("teleport", TELEPORT_CODEC, Teleport.DEFAULT);
            Limits lim = r.opt("limits", LIMITS_CODEC, new Limits(4, 16, 300, 30, "manager", true, CoopPolicy.DEFAULT));
            Storage st = r.opt("storage", STORAGE_CODEC, new Storage(false, 4096, 15, 5, 10, 90, 4, 0));
            boolean crossIslandHoppers = r.opt("protection", PROTECTION_CODEC, false);
            Features feat = r.opt("features", FEATURES_CODEC, new Features(true, false, true, true, true, 6000, 18000));
            Integrations ints = r.opt("integrations", INTEGRATIONS_CODEC,
                    new Integrations(true, "aethersky-islands", "#38BDF8", "#0EA5E9", 0.16, false, true, true, MapLabels.DEFAULT));
            Costs costs = new Costs(rc.createIslandMinor, rc.createHomeMinor, rc.resetMinor, rc.rescueMinor,
                    cd.createSeconds, cd.resetSeconds, cd.snapshotSeconds);
            return new SkyConfig(db, econ, costs, tp, lim, st,
                    crossIslandHoppers,
                    feat, ints, r.opt("commands", COMMANDS_CODEC, Commands.DEFAULT),
                    r.opt("feedback", FEEDBACK_CODEC, Feedback.DEFAULT), r.opt("retention", RETENTION, Retention.OFF),
                    r.opt("worlds", IslandWorlds.CODEC, IslandWorlds.DEFAULT), r.opt("effects", IslandEffects.CODEC, IslandEffects.EMPTY));
        });
    }

    public static ConfigHandle<SkyConfig> createHandle(
            AetherPlugin plugin, ComponentContext context, Consumer<SkyConfig> onCommit
    ) {
        Path dataPath = plugin.getDataPath();
        YamlCodec<SkyConfig> rootCodec = codec(dataPath);
        ConfigHandle<SkyConfig> handle = ConfigHandle.ofCodec("sky-config", dataPath.resolve("config.yml"), rootCodec)
                .defaultResource(() -> plugin.getResource("config.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .validateReload((previous, next) -> {
                    if (previous.teleport.rescue.y != next.teleport.rescue.y) throw new IllegalArgumentException("Void threshold changes require restart");
                    if (!previous.worlds.equals(next.worlds)) throw new IllegalArgumentException("World settings require restart");
                    if (!previous.commands.equals(next.commands)) throw new IllegalArgumentException("Command changes require restart");
                    if (!previous.database.equals(next.database) || previous.crossIslandHoppers != next.crossIslandHoppers
                            || previous.storage.preload != next.storage.preload || previous.storage.hotCacheSize != next.storage.hotCacheSize
                            || previous.storage.hotCacheMinutes != next.storage.hotCacheMinutes || !previous.economy.currency.equals(next.economy.currency)) {
                        throw new IllegalArgumentException("Database, cache, currency and cross-island hopper changes require restart");
                    }
                })
                .onCommit(onCommit)
                .build();
        context.registerReloadable(handle);
        return handle;
    }
}
