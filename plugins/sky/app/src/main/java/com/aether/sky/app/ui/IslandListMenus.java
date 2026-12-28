package com.aether.sky.app.ui;

import com.aether.engine.item.ItemFactory;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.policy.CompiledWorldPolicy.CompiledPreset;
import com.aether.sky.app.runtime.SkyRuntime;
import com.aether.sky.app.snapshot.IslandSnapshots;
import com.aether.sky.domain.TemplateHierarchy;
import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Builds dynamic list entries (gallery, candidates, people, homes, inbox, and snapshots). */
final class IslandListMenus {
    private static final DateTimeFormatter LOCAL_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final List<Material> GALLERY_ICONS = List.of(
            Material.GRASS_BLOCK, Material.OAK_SAPLING, Material.CHERRY_SAPLING, Material.MOSS_BLOCK, Material.SANDSTONE
    );
    private static final Set<String> PICK_TARGET_BRANCHES = Set.of("kick", "transfer", "assign", "uncoop", "unban");

    private final SkyUi ui;
    private final SkyRuntime sky;
    private final IslandMenus menus;

    IslandListMenus(SkyUi ui, IslandMenus menus) {
        this.ui = ui;
        sky = ui.runtime;
        this.menus = menus;
    }

    List<Entry> presets(Player p) {
        Island own = sky.member(p.getUniqueId());
        IslandData data = own == null ? null : sky.repository().cached(own.id());
        if (data == null || !sky.flags.allowedIsland(data, p.getUniqueId(), "permissions")) return List.of();
        String worldKey = sky.worldDirectory.canonicalKey(p.getWorld());
        if (worldKey == null) worldKey = sky.primaryWorld();
        IslandData.WorldAccess wa = data.world(worldKey);
        var policy = sky.flags.worldPolicy(worldKey);
        String activeId = wa != null ? wa.preset() : policy.seed().defaultPreset();
        String worldLabel = sky.labels.worldLabel(p, worldKey);
        List<Entry> out = new ArrayList<>();
        for (CompiledPreset preset : policy.seed().presets().values()) {
            out.add(presetEntry(p, worldKey, preset, activeId, worldLabel));
        }
        return out;
    }

    private Entry presetEntry(Player p, String worldKey, CompiledPreset preset, String activeId, String worldLabel) {
        String presetId = preset.id();
        String title = sky.labels.presetLabel(p, worldKey, presetId);
        String desc = sky.labels.presetDescription(p, worldKey, presetId);
        var builder = ItemFactory.of(preset.icon()).name(Component.text(title, NamedTextColor.AQUA));
        if (desc != null && !desc.isBlank()) builder.lore(Component.text(desc, NamedTextColor.GRAY));
        builder.lore(Component.text(sky.text(p, "access.scope-world", worldLabel), NamedTextColor.GOLD));
        if (presetId.equals(activeId)) builder.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        return Entry.extension(builder.build(), click -> ui.commands.run(p, "preset", presetId + " " + worldKey));
    }

    List<Entry> gallery(Player p) {
        var entries = new ArrayList<Entry>();
        var catalogList = sky.blueprints.unlocked(p, "");
        for (int i = 0; i < catalogList.size(); i++) {
            var b = catalogList.get(i);
            Material parsed = Material.matchMaterial(b.display().icon());
            Material mat = parsed != null && parsed.isItem() ? parsed : GALLERY_ICONS.get(i % GALLERY_ICONS.size());
            var quote = sky.lifecycle.quote(b.id(), false);
            String price = quote.amount() == 0L ? sky.text(p, "menus.free")
                    : sky.text(p, "menus.cost", sky.formatMoney(quote.amount(), quote.currency()));
            var item = ItemFactory.of(mat).name(Component.text(sky.text(p, b.display().titleKey()), NamedTextColor.GREEN))
                    .lore(Component.text(sky.text(p, b.display().descriptionKey())), Component.text(price),
                            Component.text(sky.text(p, "menus.preview"))).build();
            entries.add(Entry.extension(item, click -> ui.commands.run(p,
                    click.action() == MenuClick.Action.RIGHT ? "create" : "preview", b.id())));
        }
        return entries;
    }

    ViewDataSource.PageResult candidatesPaged(Player p, String search, String branch, int offset, int limit) {
        var visible = sky.plugin.get(PlayerVisibilityService.class);
        var filter = QueryFilterState.EMPTY.withQuery(search);
        UUID viewer = p.getUniqueId();
        boolean visit = "visit".equals(branch);
        Island own = visit ? null : sky.member(viewer);
        IslandData ownData = own == null ? null : sky.repository().cached(own.id());
        var visits = new HashMap<UUID, Boolean>();
        var filtered = visible.visiblePlayers(p).filter(target -> {
            if (p.equals(target) || !filter.matchesText(target.getName())) return false;
            if (!visit) return eligibleCandidate(ownData, target.getUniqueId(), branch);
            var island = sky.member(target.getUniqueId());
            return island != null && visits.computeIfAbsent(island.id(), id -> canVisit(viewer, id));
        }).toList();
        return ViewDataSource.mapPage(filtered, offset, limit, target ->
                head(target.getUniqueId(), sky.text(p, "actions." + branch), click -> {
                    if ("coop".equals(branch)) menus.open(p, "coop", Map.of("target", target.getName()));
                    else ui.commands.run(p, branch, target.getName());
                }));
    }

    private boolean eligibleCandidate(@Nullable IslandData ownData, UUID target, String branch) {
        if ("invite".equals(branch)) {
            return sky.member(target) == null && (ownData == null || !ownData.bans().contains(target));
        }
        if ("coop".equals(branch)) {
            return ownData != null && !ownData.members().containsKey(target) && !ownData.bans().contains(target);
        }
        return true;
    }

    private boolean canVisit(UUID viewer, UUID island) {
        var entry = sky.repository().directory.entry(island);
        if (entry == null || entry.frozen() || entry.access().banned(viewer)) return false;
        var uniform = entry.access().uniformEntry(viewer);
        if (Boolean.TRUE.equals(uniform) || sky.invitations.invited(entry, viewer)) return true;
        if (uniform != null) return false;
        var data = sky.repository().cached(entry);
        if (data == null) return false;
        var spot = data.homes().get(data.defaultHome(false));
        var dim = spot == null ? null : sky.worldDirectory.find(spot.world());
        return dim != null && entry.access().mayEnter(dim.index(), viewer);
    }

    private Entry head(UUID id, String lore, Consumer<MenuClick> click) {
        String name = sky.feedback.displayName(id);
        var head = IslandMenus.icon(Material.PLAYER_HEAD, name, lore);
        var skin = new SkinSource.PlayerId(id, name);
        sky.plugin.get(SkinService.class).resolveSync(skin, null).ifPresent(s -> s.applyTo(head));
        return Entry.extension(head, click);
    }

    void pick(Player p, String branch, IslandData data) {
        if (PICK_TARGET_BRANCHES.contains(branch)) {
            UUID islandId = data.id();
            menus.liveSlicedList(p, sky.text(p, "actions." + branch), (ctx, offset, limit) -> {
                var latest = sky.repository().cached(islandId);
                if (latest == null || !latest.members().containsKey(p.getUniqueId())
                        || !sky.flags.allowedIsland(latest, p.getUniqueId(), TeamCommands.requiredFlag(branch))) {
                    return ViewDataSource.PageResult.EMPTY;
                }
                Set<UUID> ids = "uncoop".equals(branch) ? latest.coops().keySet()
                        : "unban".equals(branch) ? latest.bans() : latest.members().keySet();
                List<UUID> filtered = new ArrayList<>(ids.size());
                int priority = latest.priority(p.getUniqueId());
                for (UUID id : ids) {
                    if ("uncoop".equals(branch) && !latest.coop(id)) continue;
                    if (latest.priority(id) < priority) filtered.add(id);
                }
                return ViewDataSource.mapPage(filtered, offset, limit, id ->
                        head(id, sky.text(p, "actions." + branch), click -> ui.commands.run(p, branch, id.toString())));
            }, islandId);
        } else {
            menus.liveSlicedList(p, sky.text(p, "actions." + branch),
                    (ctx, offset, limit) -> candidatesPaged(p, "", branch, offset, limit), data.id());
        }
    }

    List<Entry> coopTemplates(Player p, @Nullable IslandData data) {
        if (data == null) return List.of();
        int actorPriority = data.priority(p.getUniqueId());
        return data.templates().entrySet().stream()
                .filter(e -> e.getValue().priority() < actorPriority)
                .sorted(Comparator.<Map.Entry<String, PermissionTemplate>>comparingInt(
                                e -> "coop".equals(e.getKey()) ? 0 : 1)
                        .thenComparing(Map.Entry.<String, PermissionTemplate>comparingByValue(
                                Comparator.comparingInt(PermissionTemplate::priority).reversed()))
                        .thenComparing(Map.Entry::getKey))
                .map(e -> optionEntry(e.getKey(),
                        sky.text(p, "access.template-priority-option", sky.labels.templateName(p, data, e.getKey()), e.getValue().priority())))
                .toList();
    }

    String initialCoopTemplate(List<Entry> templates) {
        for (Entry entry : templates) {
            if ("coop".equals(entry.params().string("id"))) return "coop";
        }
        if (templates.isEmpty()) return "";
        String first = templates.getFirst().params().string("id");
        return first == null ? "" : first;
    }

    private static Entry optionEntry(String id, String label) {
        Component display = Component.text(label);
        return Entry.of(null, new TextParams() {
            @Override public @Nullable String string(String key) {
                return "id".equals(key) ? id : "label".equals(key) ? label : null;
            }
            @Override public @Nullable Component component(String key) {
                return "label".equals(key) ? display : null;
            }
        });
    }

    void templates(Player p, UUID target, IslandData data) {
        UUID actor = p.getUniqueId();
        if (actor.equals(target)) throw new SkyProblem("errors.self");
        if (!data.members().containsKey(target)) throw new SkyProblem("errors.member");
        int priority = data.priority(actor);
        PermissionCommands.checkLadder(TemplateHierarchy.checkSuperior(priority, data.priority(target), 0));
        String name = sky.feedback.displayName(target);
        UUID island = data.id();
        menus.liveList(p, sky.text(p, "menus.template"), () -> assignable(p, island, target, name), island);
    }

    private List<Entry> assignable(Player p, UUID island, UUID target, String name) {
        var data = sky.repository().cached(island);
        UUID actor = p.getUniqueId();
        if (data == null || !PermissionCommands.editable(data, actor, "", target)
                || !sky.flags.allowedIsland(data, actor, "assign")) return List.of();
        int priority = data.priority(actor);
        return data.templates().entrySet().stream().filter(e -> e.getValue().priority() < priority)
                .sorted(Map.Entry.<String, PermissionTemplate>comparingByValue(
                        Comparator.comparingInt(PermissionTemplate::priority).reversed()).thenComparing(Map.Entry::getKey))
                .map(e -> Entry.extension(IslandMenus.icon(Material.BOOK, sky.labels.templateName(p, data, e.getKey()),
                                sky.text(p, "menus.assign", name, e.getValue().priority())),
                        click -> ui.commands.run(p, "assign", target + " " + e.getKey()))).toList();
    }

    void inbox(Player p) {
        menus.liveList(p, sky.text(p, "menus.inbox"), () -> {
            List<Entry> entries = new ArrayList<>();
            for (var id : sky.invitations.inbox(p.getUniqueId())) {
                var island = sky.island(id);
                if (island != null) {
                    entries.add(Entry.extension(IslandMenus.icon(Material.PAPER, island.name(), sky.text(p, "menus.reply")),
                            click -> ui.commands.run(p, click.action() == MenuClick.Action.RIGHT ? "deny" : "accept", id.toString())));
                }
            }
            return entries;
        }, null);
    }

    void people(Player p, String tab) {
        UUID islandId = sky.access.requireMembership(p).id();
        menus.liveSlicedList(p, sky.text(p, "menus.people"),
                (ctx, offset, limit) -> buildPeoplePaged(p, islandId, tab, offset, limit), islandId);
    }

    private ViewDataSource.PageResult buildPeoplePaged(Player p, UUID islandId, String tab, int offset, int limit) {
        var data = sky.repository().cached(islandId);
        if (data == null || !data.members().containsKey(p.getUniqueId())) return ViewDataSource.PageResult.EMPTY;
        var people = collectPeopleIds(data, tab);
        boolean addBan = "bans".equals(tab) && sky.flags.allowedIsland(data, p.getUniqueId(), "ban");
        if (addBan) people.addFirst(p.getUniqueId());
        return ViewDataSource.mapPage(people, offset, limit, id -> addBan && id.equals(p.getUniqueId())
                ? menus.button(Material.NAME_TAG, sky.text(p, "menus.add-ban"), "", () -> menus.open(p, "add-ban"))
                : buildPersonEntry(p, data, id, tab));
    }

    private List<UUID> collectPeopleIds(IslandData data, String tab) {
        if ("bans".equals(tab)) return new ArrayList<>(data.bans());
        if ("coop".equals(tab)) return data.coops().keySet().stream().filter(data::coop).toList();
        if ("visitors".equals(tab)) {
            List<UUID> visitors = new ArrayList<>();
            for (UUID id : sky.repository().directory.onlinePlayersOnIsland(data.id())) {
                if (!data.members().containsKey(id) && !data.coop(id)) visitors.add(id);
            }
            return visitors;
        }
        return new ArrayList<>(data.members().keySet());
    }

    private Entry buildPersonEntry(Player p, IslandData data, UUID id, String tab) {
        return switch (tab) {
            case "bans" -> head(id, sky.text(p, "menus.unban"), c -> ui.commands.run(p, "unban", id.toString()));
            case "coop" -> buildCoopEntry(p, data, id);
            case "visitors" -> head(id, sky.text(p, "menus.expel"), c ->
                    ui.commands.run(p, c.action() == MenuClick.Action.RIGHT ? "ban" : "expel", id.toString()));
            default -> buildMemberEntry(p, data, id);
        };
    }

    private Entry buildCoopEntry(Player p, IslandData data, UUID id) {
        var coop = data.coops().get(id);
        String template = sky.labels.templateName(p, data, coop.template());
        boolean permanent = coop.expires() == Long.MAX_VALUE;
        long minutes = Math.max(0, Math.ceilDiv(coop.expires() - System.currentTimeMillis(), 60_000L));
        String lore = permanent ? sky.text(p, "menus.uncoop-permanent", template) : sky.text(p, "menus.uncoop", template, minutes);
        return head(id, lore, c -> {
            if (c.action() == MenuClick.Action.LEFT) ui.commands.run(p, "uncoop", id.toString());
            if (!permanent && c.action() == MenuClick.Action.RIGHT) ui.commands.run(p, "coop", id + " +30m");
        });
    }

    private Entry buildMemberEntry(Player p, IslandData data, UUID id) {
        boolean protectedTarget = id.equals(p.getUniqueId()) || id.equals(data.owner());
        String template = sky.labels.templateName(p, data, data.members().get(id).template());
        String lore = protectedTarget ? template : sky.text(p, "menus.templates", template);
        return head(id, lore, c -> onMemberClick(p, id, protectedTarget, c));
    }

    private void onMemberClick(Player p, UUID id, boolean protectedTarget, MenuClick c) {
        if (protectedTarget) return;
        if (c.isShiftClick()) ui.commands.run(p, c.action() == MenuClick.Action.RIGHT ? "ban" : "kick", id.toString());
        else if (c.action() == MenuClick.Action.RIGHT) ui.commands.run(p, "expert", id.toString());
        else if (c.action() == MenuClick.Action.LEFT) ui.commands.run(p, "assign", id.toString());
    }

    void homes(Player p) {
        var data = sky.access.require(p, "");
        menus.liveList(p, sky.text(p, "menus.homes"), () -> {
            var current = sky.repository().cached(data.id());
            if (current == null || !current.members().containsKey(p.getUniqueId())) return List.of();
            var entries = new ArrayList<Entry>();
            String primary = current.defaultHome(true);
            current.homes().forEach((name, h) -> {
                if (IslandData.VISIT_HOME.equals(name)) return;
                String text = "main".equals(name) ? sky.text(p, "main-home") : name;
                if (name.equals(primary)) text = sky.text(p, "primary-label", text);
                String worldLabel = sky.labels.worldLabel(p, h.world());
                String coords = sky.text(p, "menus.home-coords", worldLabel,
                        (int) Math.floor(h.x()), (int) Math.floor(h.y()), (int) Math.floor(h.z()));
                entries.add(Entry.extension(IslandMenus.icon(Material.ENDER_PEARL, text, sky.text(p, "menus.home", coords)),
                        click -> ui.commands.run(p, click.action() == MenuClick.Action.RIGHT ? "homeedit" : "go", name)));
            });
            entries.add(Entry.extension(IslandMenus.icon(Material.COMPASS, sky.text(p, "menus.add"), sky.text(p, "menus.create")),
                    click -> menus.open(p, "addhome")));
            entries.add(menus.button(Material.COMPASS, sky.text(p, "menus.set-visit"), "", () -> ui.commands.run(p, "home", "setvisit")));
            entries.add(menus.button(Material.TNT, sky.text(p, "menus.reset-homes"), "", () -> ui.commands.run(p, "home", "reset")));
            return entries;
        }, data.id());
    }

    void snapshots(Player p) {
        var island = sky.access.requireMembership(p);
        menus.liveList(p, sky.text(p, "menus.snapshots"),
                ViewDataSource.async((ctx, offset, limit) -> sky.snapshots.listMeta(island.id()).thenApply(metas -> {
                    Island current = sky.island(island.id());
                    if (current == null) return ViewDataSource.PageResult.EMPTY;
                    boolean owner = current.owner().equals(p.getUniqueId());
                    boolean restore = owner && p.hasPermission("aethersky.rollback");
                    boolean capture = owner && p.hasPermission("aethersky.snapshot");
                    return ViewDataSource.mapPage(metas, offset, limit, capture ? () ->
                            Entry.extension(IslandMenus.icon(Material.CLOCK, sky.text(p, "menus.capture"), sky.text(p, "menus.all")),
                                    c -> ui.commands.run(p, "snapshot", "")) : null,
                            meta -> snapshotEntry(p, meta, restore));
                })), island.id());
    }

    private Entry snapshotEntry(Player p, IslandSnapshots.SnapshotMeta meta, boolean restore) {
        String time = LOCAL_TS.format(Instant.ofEpochMilli(meta.createdMillis()));
        String chunks = sky.text(p, "menus.snapshot-chunks", meta.chunkCount());
        var icon = ItemFactory.of(Material.RECOVERY_COMPASS)
                .name(Component.text(time, NamedTextColor.AQUA))
                .lore(Component.text(chunks, NamedTextColor.GRAY),
                        Component.text(sky.text(p, restore ? "menus.restore" : "menus.readonly"), NamedTextColor.GOLD))
                .build();
        return Entry.extension(icon, c -> {
            if (restore) ui.commands.run(p, "rollback", meta.id());
        });
    }
}
