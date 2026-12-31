package com.aether.sky.app.blueprint;

import org.bukkit.command.CommandSender;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.item.ItemCustomData;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkTemplateImporters;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.blueprint.SchematicCommand.Action;
import com.aether.sky.app.i18n.SkyFeedback;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/** Handles blueprint selection and capture by administrators. */
public final class BlueprintEditor {
    private final AetherPlugin plugin;
    private final BlueprintPlacement placement;
    private final SkyService sky;
    private final SkyFeedback feedback;
    private final BlueprintCatalog catalog;
    private final SessionRegistry sessions;
    private final BackgroundIoExecutor disk;
    private SessionKey<BlueprintSelection> stateKey;

    public BlueprintEditor(AetherPlugin plugin, SkyService sky, SkyFeedback feedback, BlueprintCatalog catalog,
                           BlueprintPlacement placement) {
        this.placement = placement;
        this.plugin = plugin;
        this.sky = sky;
        this.feedback = feedback;
        this.catalog = catalog;
        sessions = plugin.get(SessionRegistry.class);
        disk = plugin.io(BackgroundIoExecutor.IoDomain.DISK);
    }

    public void install(com.aether.core.kernel.ResourceScope scope) {
        stateKey = sessions.keys().register("aethersky:blueprint_state",
                ignored -> new BlueprintSelection(), state -> state.overlay.close(), true, scope);
    }

    private @Nullable BlueprintSelection state(UUID id) {
        AetherSession session = sessions.find(id);
        return session == null ? null : session.get(stateKey);
    }

    private @Nullable BlueprintSelection stateOrCreate(UUID id) {
        AetherSession session = sessions.find(id);
        return session == null ? null : session.getOrCreate(stateKey);
    }

    public void selection(Player player, RegionBox box, int ticks) {
        var state = stateOrCreate(player.getUniqueId());
        if (state != null) plugin.get(SceneOverlayKit.class).selection(
            state.overlay, player.getUniqueId(), player.getWorld(), box, ticks);
    }

    public void preview(Player player, String id) {
        UUID uid = player.getUniqueId();
        BlueprintSelection state = stateOrCreate(uid);
        if (state == null) return;
        if ("exit".equals(id)) {
            state.overlay.clear();
            return;
        }
        List<Blueprint> options = catalog.unlocked(player, id);
        int selected = index(options, id);
        Blueprint option = options.get(selected);
        Blueprint next = options.get((selected + 1) % options.size());
        player.closeInventory();
        Location anchor = player.getEyeLocation();
        anchor.add(anchor.getDirection().multiply(4));
        var links = feedback.link(sky.message("choose"), "create", option.id())
            .append(feedback.link(sky.message("next"), "preview", next.id()))
            .append(feedback.link(sky.message("exit"), "preview", "exit"));
        var kit = plugin.get(SceneOverlayKit.class);
        var overlay = state.overlay.replace();
        var reply = plugin.scheduler().replyTo(player);
        catalog.template(option.id(), World.Environment.NORMAL)
            .thenAcceptAsync(t -> {
                if (!state.overlay.owns(overlay) || sessions.findOnline(player) == null) return;
                if (!catalog.require(option.id()).unlocked(player)) throw new SkyProblem("errors.unlock");
                BlueprintGeometry.checkSize(t);
                kit.preview(overlay, uid, anchor, t, 600);
            }, disk)
            .whenComplete((ignored, failure) -> {
                if (!state.overlay.owns(overlay) || failure == null && overlay.isClosed()) return;
                if (failure != null) {
                    overlay.close();
                    reply.accept(feedback.errorMessage(player, failure));
                } else {
                    reply.accept(links);
                }
            });
    }

    private static int index(List<Blueprint> available, String id) {
        if (id.isBlank()) return 0;
        for (int i = 0; i < available.size(); i++) if (available.get(i).id().equals(id)) return i;
        throw new SkyProblem("errors.blueprint", id);
    }

    public void stop(Player player) {
        BlueprintSelection state = state(player.getUniqueId());
        if (state != null) state.overlay.clear();
    }

    public void wand(Player player) {
        var item = catalog.primary().placement().wand().build(player);
        var wand = ItemCustomData.update(item, w -> w.putBoolean("sky_wand", true));
        if (!player.getInventory().addItem(wand).isEmpty()) throw new SkyProblem("addons.space");
        player.sendMessage(sky.message("wand", sky.commands().adminCommand("saveblueprint")));
        player.sendMessage(sky.message("schem-wand"));
    }

    public Listener wandListener() {
        return new Listener() {
            @EventHandler public void onPlayerInteract(PlayerInteractEvent event) { select(event); }
        };
    }

    private void select(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND || event.getClickedBlock() == null || event.getItem() == null) return;
        Player player = event.getPlayer();
        if (!player.hasPermission("aethersky.admin")) return;
        if (!ItemCustomData.readBoolean(event.getItem(), "sky_wand", false)) return;
        event.setCancelled(true);
        Action action = event.getAction().isLeftClick() ? Action.POS1 : player.isSneaking() ? Action.ORIGIN : Action.POS2;
        try {
            mark(player, action, event.getClickedBlock().getLocation());
        } catch (SkyProblem problem) {
            feedback.failure(player, problem);
        }
    }

    public List<String> suggestions(CommandSender sender) {
        return SchematicCommand.suggestions(sender instanceof Player);
    }

    public void command(CommandSender sender, String args) {
        var request = SchematicCommand.parse(args);
        if (request.action().playerOnly) {
            if (!(sender instanceof Player player)) throw new SkyProblem("player-only");
            selection(player, request);
            return;
        }
        switch (request.action()) {
            case LIST -> sender.sendMessage(sky.message("schem-list", catalog.options().stream()
                    .map(Blueprint::id).collect(Collectors.joining(", "))));
            case IMPORT -> importFile(sender, request.name());
            case EXPORT -> exportFile(sender, request.name());
            case CLEARCACHE -> complete(sender, catalog.clearCache(), sky.message("done"));
            case DELETE -> complete(sender, catalog.delete(request.name()), sky.message("done"));
            case RENAME -> complete(sender, catalog.rename(request.name(), request.words()[3]), sky.message("done"));
            default -> throw new IllegalStateException("Unregistered file action " + request.action());
        }
    }

    private void selection(Player player, SchematicCommand request) {
        switch (request.action()) {
            case POS1, POS2, ORIGIN -> mark(player, request.action(), player.getLocation());
            case SHOW -> {
                if (request.flag(2, true)) show(player, selected(player));
                else stop(player);
            }
            case SAVE -> save(player, request.name(), request.flag(3, false));
            case PASTE -> complete(player, placement.manual(request.name(), player.getLocation(),
                    player.getName(), request.options()), sky.message("done"));
            default -> throw new SkyProblem("schem-usage");
        }
    }

    private void mark(Player player, Action action, Location pos) {
        var state = stateOrCreate(player.getUniqueId());
        if (state == null) return;
        var point = new BlueprintGeometry.Point(pos.getBlockX(), pos.getBlockY(), pos.getBlockZ());
        state.mark(player.getWorld().getUID(), action, point);
        switch (action) {
            case POS1 -> player.sendMessage(sky.message("start"));
            case POS2 -> player.sendMessage(sky.message("schem-end"));
            case ORIGIN -> player.sendMessage(sky.message("schem-origin", point.x(), point.y(), point.z()));
            default -> throw new SkyProblem("schem-usage");
        }
        if (action != Action.ORIGIN && state.box(player.getWorld().getUID()) != null) show(player, state);
    }

    private BlueprintSelection selected(Player player) {
        var state = state(player.getUniqueId());
        if (state == null) throw new SkyProblem("errors.selection", sky.commands().adminCommand("wand"));
        return state;
    }

    private RegionBox region(Player player, BlueprintSelection state) {
        var box = state.box(player.getWorld().getUID());
        if (box == null) throw new SkyProblem("errors.selection", sky.commands().adminCommand("wand"));
        return box;
    }

    private void show(Player player, BlueprintSelection state) {
        RegionBox box = region(player, state);
        int width = box.maxX() - box.minX() + 1, depth = box.maxZ() - box.minZ() + 1;
        int height = box.maxY() - box.minY() + 1;
        player.sendMessage(sky.message("schem-size", width, height, depth, (long) width * height * depth));
        state.display(plugin, player.getUniqueId(), player.getWorld(), box, catalog.primary().placement().glassWalls());
    }

    public void save(Player player, String id) { save(player, id, false); }

    private void save(Player player, String id, boolean saveAir) {
        catalog.validateName(id);
        var state = selected(player);
        var box = region(player, state);
        var captured = BlueprintCapture.capture(plugin, player.getWorld(), box, state.origin(box), saveAir);
        complete(player, captured.thenCompose(t -> catalog.save(id, t)), sky.message("saved", id));
    }

    public void importFile(CommandSender sender, String name) {
        Path input = catalog.importPath(name);
        String id = name.substring(0, name.indexOf('.'));
        catalog.validateName(id);
        var imported = plugin.get(ChunkTemplateImporters.class).load(input).thenCompose(t -> catalog.save(id, t));
        complete(sender, imported, sky.message("imported", id));
    }

    private void exportFile(CommandSender sender, String id) {
        catalog.require(id);
        var path = catalog.importPath(id + ".schem");
        var formats = plugin.get(ChunkTemplateImporters.class);
        var export = catalog.template(id, World.Environment.NORMAL).thenCompose(t -> formats.exportSponge(path, t));
        complete(sender, export, sky.message("schem-export", id));
    }

    private void complete(CommandSender sender, CompletableFuture<Void> operation, Component ok) {
        var reply = plugin.scheduler().replyTo(sender);
        operation.handle((v, error) -> error == null ? ok : feedback.errorMessage(sender, error)).thenAccept(reply);
    }
}
