package com.aether.sky.addon.decor;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.ui.view.core.ViewDataSource;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Persistent holograms and interactive NPC guides with spatial lazy per-island rendering. */
public final class DecorPlugin extends AetherPlugin {
    static final String MANAGE = "sky_decor:manage";
    private static final Pattern SKIN_PATTERN = Pattern.compile("[A-Za-z0-9_]{0,16}");

    enum Action { TEXT, INTRO, MENU, TRAVEL }
    record Config(int viewRange, double eyeOffset, int maxTextLength, boolean allowExternalSkins,
                  Set<Action> allowedActions, HologramStyle hologram) {
        boolean text() { return allowedActions.contains(Action.TEXT); }
        boolean guides() { return allowedActions.size() > (text() ? 1 : 0); }
    }
    record Element(UUID id, UUID island, IslandSpot spot, Action action,
                   String label, String skin, String target, UUID revision) {}

    static final YamlCodec<Config> CONFIG_CODEC = YamlCodec.record(
            YamlCodec.intRange(8, 96).optional("view-range", 40),
            YamlCodec.doubleRange(0.0, 4.0).optional("hologram-eye-offset", 1.4),
            YamlCodec.intRange(16, 256).optional("max-text-length", 96),
            YamlCodec.BOOL.optional("allow-external-skins", true),
            YamlCodec.listOf(YamlCodec.enumOf(Action.class)).optional("allowed-guide-actions", List.of(Action.values())),
            HologramStyle.CODEC.optional("hologram", HologramStyle.DEFAULT),
            (range, offset, maxLen, extSkins, actions, style) -> new Config(
                    range, offset, maxLen, extSkins, Set.copyOf(actions), style));

    private final Map<UUID, Map<UUID, Element>> elements = new ConcurrentHashMap<>();
    private ConfigHandle<Config> configHandle;
    private SkyService sky;
    private DecorScenes sceneManager;
    private volatile @Nullable DecorStorage storage;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        sky.worldPermission(MANAGE, "manage");
        configHandle = sky.registerConfig(this, ctx, "sky-decor", "config.yml", CONFIG_CODEC,
                builder -> builder.afterCommit(ignored -> sceneManager.rerenderSpawned()));
        sceneManager = new DecorScenes(this, sky, elements, configHandle::get);
        var scope = ctx.scope();
        registerListener(sceneManager);
        scope.own(sky.onIslandEnter(sceneManager::spawnForIsland));
        scope.own(get(SharedDatabaseRegistry.class).onPublishAsync("aether-sky", handle -> attachDatabase(ctx, handle)));
        var admin = new DecorAdmin(this, sky);
        scope.own(sky.commands().admin("decor", admin::run, admin::suggest));
        scope.own(sky.commands().player("decor", this::command));
        scope.own(sky.views().extension(this, "sky_decor:edit", Material.ARMOR_STAND, "addons.decor", "decor"));
        sky.views().register(this, scope, "ornament");
        scope.own(sky.views().submission("apply_decor", this::apply));
        scope.own(sky.onReady(() -> sky.occupiedIslands().forEach(sceneManager::spawnForIsland)));
        scope.own(scheduler().runAsyncRepeating(60_000L, 60_000L, sceneManager::sweepIdle));
        scope.onClose(sceneManager::shutdown);
    }

    private CompletableFuture<Void> attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle handle) {
        return io(BackgroundIoExecutor.IoDomain.DATABASE).run(() -> {
            var store = new DecorStorage(handle.pool(), handle.table("sky_decor_elements"), handle.table("sky_islands"));
            storage = store;
            ctx.scope().own(handle.registerTable("sky_decor_elements", List.of(), s -> {
                sceneManager.resetAll();
                store.load(s, e -> group(e.island).put(e.id, e));
            }));
            ctx.scope().own(sky.onReset("sky_decor", island -> new SkyService.ResetChange(
                    s -> store.reset(s, island.id()), () -> sceneManager.forgetIsland(island.id()), false)));
        });
    }

    private Map<UUID, Element> group(UUID island) { return elements.computeIfAbsent(island, k -> new ConcurrentHashMap<>()); }

    private void command(Player p, String args) {
        var island = sky.require(p, "");
        if (args.isBlank()) {
            openDecorList(p, island);
            return;
        }
        var parts = args.strip().split(" +");
        if ("add".equals(parts[0])) {
            if (parts.length > 2 || parts.length == 2 && !"guide".equalsIgnoreCase(parts[1])) {
                throw new SkyProblem("errors.invalid");
            }
            editor(p, null, parts.length == 2);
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
        var source = ViewDataSource.syncSliced((context, offset, limit) ->
                decorPage(p, island, actor, offset, limit));
        sky.views().list(p, sky.text(p, "addons.decor"), source, island.id());
    }

    private ViewDataSource.PageResult decorPage(Player p, Island island, UUID actor, int offset, int limit) {
        if (!island.sameIsland(sky.member(actor))) return ViewDataSource.PageResult.EMPTY;
        var cfg = config();
        var rights = new HashMap<String, Boolean>();
        var visible = elements.getOrDefault(island.id(), Map.of()).values().stream()
                .filter(e -> rights.computeIfAbsent(e.spot.world(), key -> sky.allowed(island.id(), key, actor, MANAGE)))
                .sorted(Comparator.comparing(Element::id)).toList();
        boolean canAdd = sky.allowed(island.id(), p.getWorld(), actor, MANAGE);
        boolean text = canAdd && cfg.text();
        int header = (text ? 1 : 0) + (canAdd && cfg.guides() ? 1 : 0);
        int count = header + visible.size();
        List<Entry> page = new ArrayList<>(Math.min(limit, count));
        for (int i = offset; i < count && page.size() < limit; i++) {
            if (i >= header) {
                var e = visible.get(i - header);
                page.add(sky.views().button(e.action == Action.TEXT ? Material.OAK_SIGN : Material.PLAYER_HEAD,
                        MessageBundle.plain(p, display(e)), sky.text(p, "addons.ornament-edit"), () -> editor(p, e, e.action != Action.TEXT)));
            } else {
                boolean guide = !text || i > 0;
                page.add(sky.views().button(guide ? Material.PLAYER_HEAD : Material.OAK_SIGN,
                        sky.text(p, guide ? "addons.guide" : "addons.ornament-add"), "", () -> editor(p, null, guide)));
            }
        }
        return new ViewDataSource.PageResult(page, count, count);
    }

    private void handleElementCommand(Player p, Island island, String[] parts) {
        if (parts.length < 2 || parts.length > 3 || "new".equals(parts[1])) throw new SkyProblem("errors.invalid");
        var old = required(island, parts[1]);
        if (!sky.allowed(island.id(), old.spot.world(), p.getUniqueId(), MANAGE)) {
            throw new SkyProblem("errors.denied", MANAGE);
        }
        if (parts.length > 2 && !old.revision.toString().equals(parts[2])) throw new SkyProblem("addons.stale");
        if ("edit".equals(parts[0])) {
            editor(p, old, old.action != Action.TEXT);
        } else if ("move".equals(parts[0])) {
            IslandSpot destination = IslandSpot.capture(sky, island, p);
            save(p, island, old, new Element(old.id, old.island, destination,
                    old.action, old.label, old.skin, old.target, UUID.randomUUID()));
        } else if ("delete".equals(parts[0])) {
            Component label = display(old);
            String title = MessageBundle.plain(p, label);
            sky.commands().confirm(p, sky.text(p, "addons.ornament-remove", title), label, viewer -> save(viewer, island, old, null));
        } else {
            throw new SkyProblem("errors.invalid");
        }
    }

    Element required(Island island, String id) {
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

    private Config editorConfig(Player p, @Nullable Element e, boolean guide) {
        Config cfg = config();
        if (e == null) {
            sky.require(p, MANAGE);
            if (!(guide ? cfg.guides() : cfg.text())) throw new SkyProblem("errors.invalid");
        } else {
            var island = sky.require(p, "");
            if (!island.id().equals(e.island) || elements.getOrDefault(e.island, Map.of()).get(e.id) != e) {
                throw new SkyProblem("addons.stale");
            }
            if (!sky.allowed(e.island, e.spot.world(), p.getUniqueId(), MANAGE)) throw new SkyProblem("errors.denied", MANAGE);
        }
        return cfg;
    }

    private void editor(Player p, @Nullable Element e, boolean guide) {
        Config cfg = editorConfig(p, e, guide);
        Set<Action> allowed = cfg.allowedActions();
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
        String skin = action == Action.TEXT ? "" : args.getOrDefault("skin", "").strip();
        if (action != Action.TEXT && skin.isEmpty()) skin = p.getName();
        String target = action == Action.TRAVEL ? args.getOrDefault("target", "").strip() : "";
        validateFields(cfg, action, label, skin, target);
        save(p, island, old, new Element(old == null ? UUID.randomUUID() : old.id, island.id(),
                spot, action, label, skin, target, UUID.randomUUID()));
    }

    static Action parseAction(String raw, Config cfg) {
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
        if (target.length() > 64 || target.chars().anyMatch(Character::isISOControl) || !SKIN_PATTERN.matcher(skin).matches()) throw new SkyProblem("errors.invalid");
    }

    private void save(Player p, Island island, @Nullable Element old, @Nullable Element next) {
        String worldKey = (next != null ? next.spot : Objects.requireNonNull(old).spot).world();
        String source = old == null ? worldKey : old.spot.world();
        sky.commands().done(p, sky.exclusiveMove(island, source, worldKey, p.getUniqueId(), MANAGE,
                () -> commit(island, old, next)));
    }

    Config config() { return configHandle.get(); }

    List<Element> snapshot(Island island, boolean guide) {
        var group = elements.get(island.id());
        if (group == null) return List.of();
        return group.values().stream().filter(e -> (e.action != Action.TEXT) == guide)
                .sorted(Comparator.comparing(Element::id)).toList();
    }

    CompletableFuture<Void> commit(Island island, @Nullable Element old, @Nullable Element next) {
        var store = storage;
        if (store == null) throw new SkyProblem("loading");
        UUID id = old == null ? Objects.requireNonNull(next).id : old.id;
        var grp = elements.get(island.id());
        if (old != null && grp == null) throw new SkyProblem("addons.stale");
        verifyMutable(island, grp == null ? Map.of() : grp, id, old);
        if (next != null) {
            var cfg = config();
            if (!next.island.equals(island.id()) || !cfg.allowedActions.contains(next.action)) throw new SkyProblem("errors.invalid");
            validateFields(cfg, next.action, next.label, next.skin, next.target);
        }
        return store.commit(old, next)
                .thenRun(() -> applyCommitted(island.id(), group(island.id()), id, next));
    }

    CompletableFuture<Void> clear(Island island, boolean guide, List<Element> expected) {
        var store = storage;
        if (store == null) throw new SkyProblem("loading");
        if (!snapshot(island, guide).equals(expected)) throw new SkyProblem("addons.stale");
        var grp = elements.get(island.id());
        if (grp == null || expected.isEmpty()) throw new SkyProblem("addons.stale");
        return store.clear(island.id(), guide, expected.size())
                .thenRun(() -> expected.forEach(e -> applyCommitted(island.id(), grp, e.id, null)));
    }

    private void verifyMutable(Island island, Map<UUID, Element> grp, UUID id, @Nullable Element old) {
        Element current = grp.get(id);
        if (current != old) throw new SkyProblem("addons.stale");
        if (old == null && grp.size() >= sky.cap(island, "decor", 4)) {
            throw new SkyProblem("addons.limit");
        }
    }

    private void applyCommitted(UUID islandId, Map<UUID, Element> grp, UUID id, @Nullable Element next) {
        if (next != null) {
            grp.put(id, next);
            sceneManager.placed(next);
        } else {
            grp.remove(id);
            if (grp.isEmpty()) elements.remove(islandId, grp);
            sceneManager.hide(id);
        }
    }

    void onInteract(Player p, VirtualInteraction event, Element e, Location pos) {
        if (event.kind() != VirtualInteraction.Kind.INTERACT || !pos.getWorld().equals(p.getWorld())) return;
        if (!config().allowedActions.contains(e.action)) return;
        double dx = pos.getX() - p.getX(), dy = pos.getY() - p.getY(), dz = pos.getZ() - p.getZ();
        var grp = elements.get(e.island);
        if (dx * dx + dy * dy + dz * dz > 36 || grp == null || grp.get(e.id) != e || sky.island(e.island) == null) return;
        if (p.isSneaking() && sky.allowed(e.island, pos.getWorld(), p.getUniqueId(), MANAGE)) {
            // The normal command path loads an evicted island and renders any membership or revision rejection.
            sky.commands().run(p, "decor", "edit " + e.id + " " + e.revision);
            return;
        }
        switch (e.action) {
            case MENU -> sky.commands().run(p, "menu", "");
            case TRAVEL -> handleTravel(p, e);
            case INTRO, TEXT -> p.sendMessage(display(e));
        }
    }

    private void handleTravel(Player p, Element e) {
        if (e.target.isBlank()) {
            sky.views().open(p, "homes", Map.of());
        } else if (e.target.startsWith("warp:")) {
            // A guide supplies a destination only. Never let a label select a warp management operation.
            if (sky.commands().commands().contains("warp")) sky.commands().run(p, "warp", "go " + e.target.substring(5).strip());
            else p.sendMessage(sky.message("errors.command"));
        } else {
            sky.commands().run(p, "go", e.target);
        }
    }

    Component display(Element e) {
        Component sampled = sceneManager.sampled(e.id);
        if (sampled != null) return sampled;
        return initial(e, configHandle.get());
    }

    Component initial(Element e, Config config) {
        if (e.label.isEmpty()) return sky.message("addons.guide");
        return SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, config.hologram().lines(e.label));
    }
}
