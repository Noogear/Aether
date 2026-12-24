package com.aether.sky.addon.decor;

import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlSession;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyChangeEvent;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyReadyEvent;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.EquipmentSlot;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class DecorService implements Listener, AutoCloseable {
    static final String MANAGE = "sky_decor:manage";
    enum Action { TEXT, INTRO, MENU, TRAVEL }
    private record Element(UUID id, UUID island, IslandSpot spot, Action action, String label, String skin, UUID revision) {}
    private final Map<UUID, Map<UUID, Element>> elements = new ConcurrentHashMap<>();
    private final Map<UUID, SceneHandle> scenes = new ConcurrentHashMap<>();
    private final String table;
    private final DecorPlugin plugin;
    private final SkyService sky;
    private volatile boolean closed;

    DecorService(DecorPlugin plugin, SkyService sky) {
        this.plugin = plugin;
        this.sky = sky;
        table = sky.table("sky_decor_elements");
        sky.storage().migrate("sky_decor", List.of(new SchemaMigration(1, "Island scene elements", List.of(
                "CREATE TABLE " + table + "(id VARCHAR(36) PRIMARY KEY,island_id VARCHAR(36) NOT NULL," + IslandSpot.DDL +
                        ",action_type VARCHAR(16) NOT NULL,label VARCHAR(192) NOT NULL,skin VARCHAR(16) NOT NULL," +
                        "FOREIGN KEY(island_id) REFERENCES " + sky.table("sky_islands") + "(id) ON DELETE CASCADE)",
                "CREATE INDEX " + table + "_island ON " + table + "(island_id)"))));
    }

    void load(SqlSession s) {
        s.forEachRow("SELECT id,island_id," + IslandSpot.COLUMNS + ",action_type,label,skin FROM " + table,
                SqlSession.ParamBinder.NONE, row -> {
                    var e = new Element(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)),
                            IslandSpot.read(row, 3), Action.valueOf(row.getString(9)), row.getString(10), row.getString(11), UUID.randomUUID());
                    group(e.island).put(e.id, e);
                });
    }

    private Map<UUID, Element> group(UUID island) {
        return elements.computeIfAbsent(island, k -> new ConcurrentHashMap<>());
    }

    void command(Player p, String args) {
        var island = sky.require(p, MANAGE);
        var parts = args.split(" ");
        if (args.isBlank()) {
            List<Entry> entries = new ArrayList<>();
            entries.add(sky.views().button(Material.ARMOR_STAND, sky.text(p, "addons.ornament-add"), "", () -> editor(p, null)));
            for (var e : group(island.id()).values()) entries.add(sky.views().button(Material.OAK_SIGN, e.label,
                    sky.text(p, "addons.ornament-edit"), () -> editor(p, e)));
            sky.views().list(p, sky.text(p, "addons.decor"), entries);
            return;
        }
        if (parts[0].equals("add")) {
            editor(p, null);
            return;
        }
        if (parts.length < 2 || "new".equals(parts[1])) throw new SkyProblem("errors.invalid");
        var old = required(island, parts[1]);
        if (parts.length > 2 && !old.revision.toString().equals(parts[2])) throw new SkyProblem("addons.stale");
        if (parts[0].equals("move")) {
            save(p, island, old, new Element(old.id, old.island, IslandSpot.capture(sky, island, p), old.action, old.label, old.skin, UUID.randomUUID()));
        } else if (parts[0].equals("delete") && sky.commands().confirm(p, "decor delete " + old.id + " " + old.revision, args,
                sky.text(p, "addons.ornament-remove", old.label))) save(p, island, old, null);
    }

    private Element required(Island island, String id) {
        var element = group(island.id()).get(UUID.fromString(id));
        if (element == null) throw new SkyProblem("addons.stale");
        return element;
    }

    private void editor(Player p, @Nullable Element e) {
        sky.views().open(p, "ornament", Map.of("id", e == null ? "new" : e.id.toString(),
                "version", e == null ? "0" : e.revision.toString(), "existing", String.valueOf(e != null),
                "label", e == null ? sky.text(p, "addons.guide") : e.label, "skin", e == null ? p.getName() : e.skin));
    }

    void apply(Player p, Map<String, String> args) {
        var island = sky.require(p, MANAGE);
        String id = args.get("id");
        Element old = "new".equals(id) ? null : required(island, id);
        if (old != null && !old.revision.toString().equals(args.get("version"))) throw new SkyProblem("addons.stale");
        var spot = old == null ? IslandSpot.capture(sky, island, p) : old.spot;
        var action = Action.valueOf(args.get("kind").toUpperCase(java.util.Locale.ROOT));
        String label = args.get("text").strip();
        String skin = args.get("skin").strip();
        if (label.isBlank() || label.length() > 96 || label.chars().anyMatch(Character::isISOControl)) throw new SkyProblem("errors.text");
        if (!skin.matches("[A-Za-z0-9_]{0,16}")) throw new SkyProblem("errors.invalid");
        var element = new Element(old == null ? UUID.randomUUID() : old.id, island.id(), spot, action, label, skin.isEmpty() ? p.getName() : skin, UUID.randomUUID());
        save(p, island, old, element);
    }

    private void save(Player p, Island island, @Nullable Element old, @Nullable Element next) {
        UUID id = old == null ? java.util.Objects.requireNonNull(next).id : old.id;
        sky.commands().done(p, sky.exclusive(island, p.getUniqueId(), MANAGE, () -> {
            var group = group(island.id());
            if (group.get(id) != old) throw new SkyProblem("addons.stale");
            if (old == null && group.size() >= sky.cap(island, "decor", 4)) throw new SkyProblem("addons.limit");
            return sky.storage().writeVoidAsync(s -> {
                if (old != null) s.update("DELETE FROM " + table + " WHERE id=?", q -> q.setString(1, id.toString()));
                if (next != null) s.update("INSERT INTO " + table + "(id,island_id," + IslandSpot.COLUMNS +
                                ",action_type,label,skin) VALUES(?,?,?,?,?,?,?,?,?,?,?)", q ->
                        next.spot.bind(q.setString(1, id.toString()).setString(2, next.island.toString()), 3)
                                .setString(9, next.action.name()).setString(10, next.label).setString(11, next.skin));
            }).thenRun(() -> {
                group.remove(id);
                if (next != null) group.put(id, next);
                plugin.scheduler().runGlobal(() -> {
                    hide(id);
                    if (next != null) show(next);
                });
            });
        }));
    }

    @EventHandler public void ready(SkyReadyEvent event) {
        elements.values().forEach(map -> map.values().forEach(this::show));
    }

    @EventHandler public void changed(SkyChangeEvent event) {
        UUID id = event.island().id();
        var group = elements.get(id);
        if (group == null) return;
        switch (event.kind()) {
            case RESTORE -> group.values().forEach(this::show);
            case DELETE, PURGE -> {
                group.keySet().forEach(this::hide);
                if (event.kind() == SkyChangeEvent.Kind.PURGE) elements.remove(id);
            }
            default -> {}
        }
    }

    private void show(Element e) {
        if (sky.island(e.island) == null || closed) return;
        if (e.action == Action.TEXT) render(e, null);
        else plugin.get(SkinService.class).resolveNamedAsync(e.skin).whenComplete((skin, error) ->
                plugin.scheduler().runGlobal(() -> render(e, skin == null ? null : skin.orElse(null))));
    }

    private void render(Element e, @Nullable ResolvedSkin skin) {
        if (closed || sky.island(e.island) == null || group(e.island).get(e.id) != e) return;
        hide(e.id);
        var pos = e.spot.location(sky);
        var route = new VirtualInteraction.EntityRoute(plugin.scheduler(), EquipmentSlot.HAND, (p, event) -> {
            if (event.kind() != VirtualInteraction.Kind.INTERACT || !pos.getWorld().equals(p.getWorld())) return;
            if (pos.distanceSquared(p.getLocation()) > 36 || group(e.island).get(e.id) != e) return;
            switch (e.action) {
                case MENU -> sky.commands().run(p, "menu", "");
                case TRAVEL -> sky.commands().run(p, "visit", e.island.toString());
                case INTRO, TEXT -> p.sendMessage(Component.text(e.label));
            }
        });
        List<SceneSpec> nodes;
        if (e.action == Action.TEXT) nodes = List.of(SceneSpec.TextNode.simple(Component.text(e.label)),
                new SceneSpec.HitboxNode(new Vector3f(0, -0.25F, 0), 2, 0.5F, true, route));
        else nodes = List.of(new SceneSpec.MannequinNode(new Vector3f(), skin,
                MannequinStyle.DEFAULT.withCustomName(Component.text(e.label), true), Map.of(), route));
        scenes.put(e.id, plugin.get(SceneEngine.class).spawnGroup(pos.getWorld(), pos.getX(), pos.getY(), pos.getZ(),
                pos.getYaw(), 0, nodes, 40));
    }

    private void hide(UUID id) {
        var previous = scenes.remove(id);
        if (previous != null) previous.close();
    }

    @Override public void close() {
        closed = true;
        scenes.values().forEach(SceneHandle::close);
        scenes.clear();
    }
}
