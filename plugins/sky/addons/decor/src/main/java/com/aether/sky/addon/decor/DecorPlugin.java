package com.aether.sky.addon.decor;

import com.aether.engine.text.MessageBundle;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSync;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.sky.api.storage.IslandSpotColumns;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Persistent holograms and interactive NPC guides with spatial lazy per-island rendering. */
public final class DecorPlugin extends AetherPlugin {
    static final String MANAGE = "sky_decor:manage";
    private static final Pattern SKIN_PATTERN = Pattern.compile("[A-Za-z0-9_]{0,16}");

    enum Action { TEXT, INTRO, MENU, TRAVEL }
    record Config(int viewRange, double eyeOffset, int maxTextLength, boolean allowExternalSkins, Set<Action> allowedActions) {}
    record Element(UUID id, UUID island, IslandSpot spot, Action action,
                   String label, Component display, String skin, String target, UUID revision) {}

    private static final YamlCodec<Config> CONFIG_CODEC = YamlCodec.record(
            YamlCodec.intRange(8, 96).optional("view-range", 40),
            YamlCodec.doubleRange(0.0, 4.0).optional("hologram-eye-offset", 1.4),
            YamlCodec.intRange(16, 256).optional("max-text-length", 96),
            YamlCodec.BOOL.optional("allow-external-skins", true),
            YamlCodec.listOf(YamlCodec.enumOf(Action.class)).optional("allowed-guide-actions", List.of(Action.values())),
            (range, offset, maxLen, extSkins, actions) -> new Config(
                    range, offset, maxLen, extSkins, Set.copyOf(actions)));

    private final Map<UUID, Map<UUID, Element>> elements = new ConcurrentHashMap<>();
    private ConfigHandle<Config> configHandle;
    private SkyService sky;
    private DecorScenes sceneManager;
    private volatile SharedDatabaseRegistry.@Nullable Handle db;
    private volatile @Nullable String table;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        sky.worldPermission(MANAGE, "manage");
        configHandle = ConfigHandle.ofCodec("sky-decor", getDataPath().resolve("config.yml"), CONFIG_CODEC)
                .defaultResource(() -> getResource("config.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .afterCommit(ignored -> sceneManager.rerenderSpawned())
                .build();
        ctx.registerReloadable(configHandle);
        var spatial = get(PlayerSpatialService.class);
        sceneManager = new DecorScenes(this, sky, elements, configHandle::get, get(SessionRegistry.class), spatial);
        var scope = ctx.scope();
        scope.own(sky.registerReloadable(configHandle));
        sceneManager.installSessions(scope);
        registerListener(sceneManager);
        scope.own(spatial.onPositionChanged(sceneManager::onPositionChanged));
        scope.own(get(SharedDatabaseRegistry.class).onPublishAsync("aether-sky", handle -> attachDatabase(ctx, handle)));
        scope.own(sky.commands().player("decor", this::command));
        scope.own(sky.views().extension(this, "sky_decor:edit", Material.ARMOR_STAND, "addons.decor", "decor"));
        sky.views().register(this, scope, "ornament");
        scope.own(sky.views().submission("apply_decor", this::apply));
        scope.own(sky.onReady(() -> sceneManager.attachOnline(spatial)));
        scope.own(scheduler().runAsyncRepeating(60_000L, 60_000L, sceneManager::sweepIdle));
        scope.onClose(sceneManager::shutdown);
    }

    private java.util.concurrent.CompletableFuture<Void> attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle handle) {
        return io(BackgroundIoExecutor.IoDomain.DATABASE).run(() -> {
            String tbl = handle.table("sky_decor_elements");
            handle.pool().migrate("sky_decor", List.of(new SchemaMigration(1, "Island scene elements", List.of(
                    "CREATE TABLE " + tbl + "(id VARCHAR(36) PRIMARY KEY,island_id VARCHAR(36) NOT NULL," + IslandSpotColumns.DDL
                            + ",action_type VARCHAR(16) NOT NULL,label VARCHAR(192) NOT NULL,skin VARCHAR(16) NOT NULL,"
                            + "target VARCHAR(64) NOT NULL DEFAULT '',"
                            + "FOREIGN KEY(island_id) REFERENCES " + handle.table("sky_islands") + "(id) ON DELETE CASCADE)",
                    "CREATE INDEX idx_sky_decor_island ON " + tbl + "(island_id)"))));
            table = tbl;
            db = handle;
            ctx.scope().own(handle.registerTable("sky_decor_elements", List.of(), s -> load(s, tbl)));
            ctx.scope().own(sky.onReset("sky_decor", island -> new SkyService.ResetChange(
                    s -> s.update("DELETE FROM " + tbl + " WHERE island_id=?", q -> q.setString(1, island.id().toString())),
                    () -> sceneManager.forgetIsland(island.id()), false)));
        });
    }

    private void load(SqlSession s, String tbl) {
        sceneManager.resetAll();
        s.forEachRow("SELECT id,island_id," + IslandSpotColumns.COLUMNS + ",action_type,label,skin,target FROM " + tbl,
                SqlSession.ParamBinder.NONE, row -> {
                    String label = row.getString(10);
                    var e = new Element(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)),
                            IslandSpotColumns.read(row, 3), Action.valueOf(row.getString(9)),
                            label, display(label), row.getString(11), row.getString(12), UUID.randomUUID());
                    group(e.island).put(e.id, e);
                });
    }

    private Map<UUID, Element> group(UUID island) { return elements.computeIfAbsent(island, k -> new ConcurrentHashMap<>()); }

    private void command(Player p, String args) {
        var island = sky.require(p, "");
        if (args.isBlank()) {
            openDecorList(p, island);
            return;
        }
        var parts = args.split(" +");
        if ("add".equals(parts[0])) {
            sky.require(p, MANAGE);
            editor(p, null, parts.length > 1 && "guide".equalsIgnoreCase(parts[1]));
            return;
        }
        handleElementCommand(p, island, parts);
    }

    private void openDecorList(Player p, Island island) {
        UUID actor = p.getUniqueId();
        boolean canPlaceHere = sky.allowed(island.id(), p.getWorld(), actor, MANAGE);
        var grp = elements.get(island.id());
        boolean hasManageable = canPlaceHere || grp != null && grp.values().stream()
                .anyMatch(e -> sky.allowed(island.id(), e.spot.world(), actor, MANAGE));
        if (!hasManageable) throw new SkyProblem("errors.denied", MANAGE);
        sky.views().list(p, sky.text(p, "addons.decor"), () -> {
            List<Entry> entries = new ArrayList<>();
            var rights = new HashMap<String, Boolean>();
            if (sky.allowed(island.id(), p.getWorld(), actor, MANAGE)) {
                entries.add(sky.views().button(Material.OAK_SIGN, sky.text(p, "addons.ornament-add"), "", () -> editor(p, null, false)));
                entries.add(sky.views().button(Material.PLAYER_HEAD, sky.text(p, "addons.guide"), "", () -> editor(p, null, true)));
            }
            var current = elements.get(island.id());
            if (current != null) {
                for (var e : current.values()) {
                    if (!rights.computeIfAbsent(e.spot.world(), world -> sky.allowed(island.id(), world, actor, MANAGE))) continue;
                    entries.add(sky.views().button(e.action == Action.TEXT ? Material.OAK_SIGN : Material.PLAYER_HEAD,
                            MessageBundle.plain(p, e.display), sky.text(p, "addons.ornament-edit"), () -> editor(p, e, e.action != Action.TEXT)));
                }
            }
            return entries;
        }, island.id());
    }

    private void handleElementCommand(Player p, Island island, String[] parts) {
        if (parts.length < 2 || "new".equals(parts[1])) throw new SkyProblem("errors.invalid");
        var old = required(island, parts[1]);
        if (!sky.allowed(island.id(), old.spot.world(), p.getUniqueId(), MANAGE)) {
            throw new SkyProblem("errors.denied", MANAGE);
        }
        if (parts.length > 2 && !old.revision.toString().equals(parts[2])) throw new SkyProblem("addons.stale");
        if ("move".equals(parts[0])) {
            IslandSpot destination = IslandSpot.capture(sky, island, p);
            if (!sky.allowed(island.id(), destination.world(), p.getUniqueId(), MANAGE)) {
                throw new SkyProblem("errors.denied", MANAGE);
            }
            save(p, island, old, new Element(old.id, old.island, destination,
                    old.action, old.label, old.display, old.skin, old.target, UUID.randomUUID()));
        } else if ("delete".equals(parts[0])) {
            String title = MessageBundle.plain(p, old.display);
            sky.commands().confirm(p, sky.text(p, "addons.ornament-remove", title), old.display, () -> save(p, island, old, null));
        } else {
            throw new SkyProblem("errors.invalid");
        }
    }

    private Element required(Island island, String id) {
        UUID uuid;
        try {
            uuid = UUID.fromString(id);
        } catch (IllegalArgumentException ex) {
            throw new SkyProblem("errors.invalid");
        }
        var grp = elements.get(island.id());
        var element = grp == null ? null : grp.get(uuid);
        if (element == null) throw new SkyProblem("addons.stale");
        return element;
    }

    private void editor(Player p, @Nullable Element e, boolean guide) {
        Set<Action> allowed = configHandle.get().allowedActions();
        sky.views().open(p, "ornament", Map.ofEntries(
                Map.entry("id", e == null ? "new" : e.id.toString()),
                Map.entry("version", e == null ? "0" : e.revision.toString()),
                Map.entry("existing", String.valueOf(e != null)),
                Map.entry("show_skin", String.valueOf(guide)),
                Map.entry("show_target", String.valueOf(guide)),
                Map.entry("allow_text", String.valueOf(!guide && allowed.contains(Action.TEXT))),
                Map.entry("allow_intro", String.valueOf(guide && allowed.contains(Action.INTRO))),
                Map.entry("allow_menu", String.valueOf(guide && allowed.contains(Action.MENU))),
                Map.entry("allow_travel", String.valueOf(guide && allowed.contains(Action.TRAVEL))),
                Map.entry("label", e == null ? "" : e.label),
                Map.entry("skin", e == null ? p.getName() : e.skin),
                Map.entry("target", e == null ? "" : e.target)
        ));
    }

    private void apply(Player p, Map<String, String> args) {
        var island = sky.require(p, "");
        Config cfg = configHandle.get();
        String id = args.getOrDefault("id", "new");
        Element old = "new".equals(id) ? null : required(island, id);
        if (old != null && !old.revision.toString().equals(args.get("version"))) throw new SkyProblem("addons.stale");
        var spot = old == null ? IslandSpot.capture(sky, island, p) : old.spot;
        if (!sky.allowed(island.id(), spot.world(), p.getUniqueId(), MANAGE)) {
            throw new SkyProblem("errors.denied", MANAGE);
        }
        Action action = parseAction(args.getOrDefault("kind", "text"), cfg);
        String label = args.getOrDefault("text", "").strip();
        String skin = args.getOrDefault("skin", "").strip();
        String target = args.getOrDefault("target", "").strip();
        validateFields(cfg, action, label, skin, target);
        save(p, island, old, new Element(old == null ? UUID.randomUUID() : old.id, island.id(),
                spot, action, label, display(label), skin.isEmpty() ? p.getName() : skin, target, UUID.randomUUID()));
    }

    private static Action parseAction(String raw, Config cfg) {
        Action action;
        try {
            action = Action.valueOf(raw.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new SkyProblem("errors.invalid");
        }
        if (!cfg.allowedActions().contains(action)) throw new SkyProblem("errors.invalid");
        return action;
    }

    static void validateFields(Config cfg, Action action, String label, String skin, String target) {
        if ((action == Action.TEXT && label.isBlank()) || label.length() > cfg.maxTextLength() || label.chars().anyMatch(Character::isISOControl)) {
            throw new SkyProblem("errors.text");
        }
        if (target.length() > 64 || !SKIN_PATTERN.matcher(skin).matches()) throw new SkyProblem("errors.invalid");
    }

    private void save(Player p, Island island, @Nullable Element old, @Nullable Element next) {
        SharedDatabaseRegistry.Handle handle = db;
        String tbl = table;
        if (handle == null || tbl == null) throw new SkyProblem("loading");
        UUID id = old == null ? Objects.requireNonNull(next).id : old.id;
        String worldKey = (next != null ? next.spot : Objects.requireNonNull(old).spot).world();
        sky.commands().done(p, sky.exclusive(island, worldKey, p.getUniqueId(), MANAGE, () -> {
            var grp = next != null ? group(island.id()) : Objects.requireNonNull(elements.get(island.id()));
            verifyMutable(island, grp, id, old);
            return handle.pool().writeVoidAsync(s -> persistChange(s, tbl, id, old, next))
                    .thenRun(() -> applyCommitted(island.id(), grp, id, next));
        }));
    }

    private void verifyMutable(Island island, Map<UUID, Element> grp, UUID id, @Nullable Element old) {
        Element current = grp.get(id);
        if (current != old) throw new SkyProblem("addons.stale");
        if (old == null && grp.size() >= sky.cap(island, "decor", 4)) {
            throw new SkyProblem("addons.limit");
        }
    }

    private static void persistChange(
            SqlSession s, String tbl, UUID id, @Nullable Element old, @Nullable Element next
    ) {
        if (old != null && next != null) {
            s.update("UPDATE " + tbl + " SET world_key=?,pos_x=?,pos_y=?,pos_z=?,yaw=?,pitch=?,"
                            + "action_type=?,label=?,skin=?,target=? WHERE id=?", q ->
                    IslandSpotColumns.bind(q, next.spot, 1).setString(7, next.action.name()).setString(8, next.label)
                            .setString(9, next.skin).setString(10, next.target).setString(11, id.toString()));
        } else if (old != null) {
            s.update("DELETE FROM " + tbl + " WHERE id=?", q -> q.setString(1, id.toString()));
        } else {
            Element created = Objects.requireNonNull(next);
            s.update("INSERT INTO " + tbl + "(id,island_id," + IslandSpotColumns.COLUMNS
                            + ",action_type,label,skin,target) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", q ->
                    IslandSpotColumns.bind(q.setString(1, id.toString()).setString(2, created.island.toString()), created.spot, 3)
                            .setString(9, created.action.name()).setString(10, created.label)
                            .setString(11, created.skin).setString(12, created.target));
        }
    }

    private void applyCommitted(UUID islandId, Map<UUID, Element> grp, UUID id, @Nullable Element next) {
        grp.remove(id);
        if (next != null) grp.put(id, next);
        else if (grp.isEmpty()) elements.remove(islandId, grp);
        if (next != null) {
            sceneManager.markSpawned(islandId);
            sceneManager.show(next);
        } else {
            sceneManager.hide(id);
        }
    }

    void onInteract(Player p, VirtualInteraction event, Element e, Location pos) {
        if (event.kind() != VirtualInteraction.Kind.INTERACT || !pos.getWorld().equals(p.getWorld())) return;
        double dx = pos.getX() - p.getX(), dy = pos.getY() - p.getY(), dz = pos.getZ() - p.getZ();
        var grp = elements.get(e.island);
        if (dx * dx + dy * dy + dz * dz > 36 || grp == null || grp.get(e.id) != e || sky.island(e.island) == null) return;
        if (p.isSneaking() && sky.allowed(e.island, pos.getWorld(), p.getUniqueId(), MANAGE)) {
            editor(p, e, e.action != Action.TEXT);
            return;
        }
        switch (e.action) {
            case MENU -> sky.commands().run(p, "menu", "");
            case TRAVEL -> handleTravel(p, e);
            case INTRO, TEXT -> p.sendMessage(e.display);
        }
    }

    private void handleTravel(Player p, Element e) {
        if (e.target.isBlank()) {
            sky.views().open(p, "homes", Map.of());
        } else if (e.target.startsWith("warp:") && sky.commands().commands().contains("warp")) {
            sky.commands().run(p, "warp", e.target.substring(5).strip());
        } else {
            sky.commands().run(p, "go", e.target);
        }
    }

    private Component display(String raw) {
        if (raw.isEmpty()) return sky.message("addons.guide");
        return SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, raw.replace("\\n", "\n"));
    }
}
