package com.aether.sky.app;

import com.aether.engine.item.ItemFactory;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.policy.CompiledWorldPolicy.CompiledPreset;
import com.aether.sky.domain.RoleLadder;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Builds dynamic list entries (gallery, candidates, people, homes, inbox, and snapshots). */
final class SkyListMenus {
    private static final DateTimeFormatter LOCAL_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final List<Material> GALLERY_ICONS = List.of(
            Material.GRASS_BLOCK, Material.OAK_SAPLING, Material.CHERRY_SAPLING, Material.MOSS_BLOCK, Material.SANDSTONE
    );
    private static final Set<String> PICK_TARGET_BRANCHES = Set.of("kick", "transfer", "role", "uncoop", "unban");

    private final SkyRuntime sky;
    private final SkyMenus menus;

    SkyListMenus(SkyRuntime sky, SkyMenus menus) {
        this.sky = sky;
        this.menus = menus;
    }

    private String label(Player p, String value) {
        if ("custom".equals(value)) return sky.text(p, "custom");
        String locale = sky.language(p.getUniqueId());
        return sky.messages.hasKey(locale, value) ? sky.messages.text(locale, value) : value;
    }

    List<Entry> presets(Player p) {
        Island own = sky.member(p.getUniqueId());
        IslandData data = own == null ? null : sky.repo.cached(own.id());
        Island standing = sky.at(p.getLocation());
        String worldKey = sky.skyWorlds.canonicalKey(p.getWorld());
        if (data == null || worldKey == null || standing == null || !standing.id().equals(data.id)) {
            return List.of();
        }
        IslandData.WorldAccess wa = data.world(worldKey);
        var policy = sky.flags.worldPolicy(worldKey);
        String activeId = wa != null ? wa.preset : policy.seed().defaultPreset();
        String worldLabel = sky.skyWorlds.label(p, worldKey);
        List<Entry> out = new ArrayList<>();
        for (CompiledPreset preset : policy.seed().presets().values()) {
            out.add(presetEntry(p, worldKey, preset, activeId, worldLabel));
        }
        return out;
    }

    private Entry presetEntry(Player p, String worldKey, CompiledPreset preset, String activeId, String worldLabel) {
        String presetId = preset.id();
        String title = sky.presetLabel(p, worldKey, presetId);
        String desc = sky.presetDescription(p, worldKey, presetId);
        var builder = ItemFactory.of(preset.icon()).name(Component.text(title, NamedTextColor.AQUA));
        if (desc != null && !desc.isBlank()) builder.lore(Component.text(desc, NamedTextColor.GRAY));
        builder.lore(Component.text(sky.text(p, "access.scope-world", worldLabel), NamedTextColor.GOLD));
        if (presetId.equals(activeId)) builder.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        return Entry.extension(builder.build(), click -> sky.commands.run(p, "preset", presetId));
    }

    List<Entry> gallery(Player p) {
        var entries = new ArrayList<Entry>();
        var catalogList = sky.blueprints.catalog();
        for (int i = 0; i < catalogList.size(); i++) {
            var b = catalogList.get(i);
            Material parsed = Material.matchMaterial(b.display().icon());
            Material mat = parsed != null && parsed.isItem() ? parsed : GALLERY_ICONS.get(i % GALLERY_ICONS.size());
            String price = b.priceMinor() == 0L ? sky.text(p, "menus.free")
                    : sky.text(p, "menus.cost", sky.formatMoney(b.priceMinor(), b.currency()));
            var item = ItemFactory.of(mat).name(Component.text(label(p, b.title()), NamedTextColor.GREEN))
                    .lore(Component.text(label(p, b.description())), Component.text(price),
                            Component.text(sky.text(p, "menus.preview"))).build();
            entries.add(Entry.extension(item, click -> sky.commands.run(p,
                    click.action() == MenuClick.Action.RIGHT ? "create" : "preview", b.id())));
        }
        return entries;
    }

    ViewDataSource.PageResult candidatesPaged(Player p, String search, String branch, int offset, int limit) {
        var visible = sky.plugin.get(PlayerVisibilityService.class);
        var filter = QueryFilterState.EMPTY.withQuery(search);
        Island own = sky.member(p.getUniqueId());
        IslandData ownData = own == null ? null : sky.repo.cached(own.id());
        List<Player> filtered = new ArrayList<>();
        for (Player target : sky.presence.players()) {
            if (p.equals(target) || !visible.canSee(p, target) || !filter.matchesText(target.getName())) continue;
            if (!eligibleCandidate(p, ownData, target.getUniqueId(), branch)) continue;
            filtered.add(target);
        }
        return ViewDataSource.mapPage(filtered, offset, limit, target ->
                head(target.getUniqueId(), sky.text(p, "actions." + branch), click -> {
                    if ("coop".equals(branch)) menus.open(p, "coop", Map.of("target", target.getName()));
                    else sky.commands.run(p, branch, target.getName());
                }));
    }

    private boolean eligibleCandidate(Player viewer, @Nullable IslandData ownData, UUID target, String branch) {
        if ("invite".equals(branch)) {
            return sky.member(target) == null && (ownData == null || !ownData.bans.contains(target));
        }
        if ("coop".equals(branch)) {
            return ownData != null && !ownData.members.containsKey(target) && !ownData.bans.contains(target);
        }
        if ("visit".equals(branch)) {
            Island island = sky.member(target);
            if (island == null) return false;
            IslandData data = sky.repo.cached(island.id());
            if (data == null) return false;
            String primaryHome = data.meta.getOrDefault("primary", "main");
            var spot = data.homes.get(primaryHome);
            String destWorld = spot != null ? sky.skyWorlds.canonicalKey(spot.world()) : sky.skyWorlds.primaryName();
            return destWorld != null && sky.enter(data, destWorld, viewer.getUniqueId());
        }
        return true;
    }

    private Entry head(UUID id, String lore, Consumer<MenuClick> click) {
        String name = sky.team.playerName(id);
        var head = SkyMenus.icon(Material.PLAYER_HEAD, name, lore);
        var skin = new SkinSource.PlayerId(id, name);
        sky.plugin.get(SkinService.class).resolveSync(skin, null).ifPresent(s -> s.applyTo(head));
        return Entry.extension(head, click);
    }

    void pick(Player p, String branch, IslandData data) {
        if (PICK_TARGET_BRANCHES.contains(branch)) {
            UUID islandId = data.id;
            menus.liveSlicedList(p, sky.text(p, "actions." + branch), (ctx, offset, limit) -> {
                var latest = sky.repo.cached(islandId);
                if (latest == null) return ViewDataSource.PageResult.EMPTY;
                Set<UUID> ids = "uncoop".equals(branch) ? latest.coops.keySet()
                        : "unban".equals(branch) ? latest.bans : latest.members.keySet();
                List<UUID> filtered = new ArrayList<>(ids.size());
                for (UUID id : ids) {
                    if (!id.equals(p.getUniqueId()) && !id.equals(latest.owner)) filtered.add(id);
                }
                return ViewDataSource.mapPage(filtered, offset, limit, id ->
                        head(id, sky.text(p, "actions." + branch), click -> sky.commands.run(p, branch, id.toString())));
            }, islandId);
        } else {
            menus.liveSlicedList(p, sky.text(p, "actions." + branch),
                    (ctx, offset, limit) -> candidatesPaged(p, "", branch, offset, limit), data.id);
        }
    }

    List<Entry> coopRoles(Player p, @Nullable IslandData data) {
        if (data == null) return List.of();
        int actorPriority = data.priority(p.getUniqueId());
        return data.roles.entrySet().stream()
                .filter(e -> e.getValue().priority() < actorPriority)
                .sorted(Comparator.<Map.Entry<String, IslandData.Role>>comparingInt(
                                e -> "coop".equals(e.getKey()) ? 0 : 1)
                        .thenComparing(Map.Entry.<String, IslandData.Role>comparingByValue(
                                Comparator.comparingInt(IslandData.Role::priority).reversed()))
                        .thenComparing(Map.Entry::getKey))
                .map(e -> optionEntry(e.getKey(),
                        sky.text(p, "access.role-priority-option", sky.roleName(p, e.getKey()), e.getValue().priority())))
                .toList();
    }

    String initialCoopRole(List<Entry> roles) {
        for (Entry entry : roles) {
            if ("coop".equals(entry.params().string("id"))) return "coop";
        }
        if (roles.isEmpty()) return "";
        String first = roles.getFirst().params().string("id");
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

    void roles(Player p, UUID target, IslandData data) {
        UUID actor = p.getUniqueId();
        if (actor.equals(target)) throw new SkyProblem("errors.self");
        if (!data.members.containsKey(target)) throw new SkyProblem("errors.member");
        int priority = data.priority(actor);
        PermissionActions.checkLadder(RoleLadder.checkSuperior(priority, data.priority(target), 0));
        String name = sky.team.playerName(target);
        menus.liveList(p, sky.text(p, "menus.role"), () -> data.roles.entrySet().stream()
                .filter(e -> e.getValue().priority() < priority)
                .sorted(Map.Entry.<String, IslandData.Role>comparingByValue(
                        Comparator.comparingInt(IslandData.Role::priority).reversed()).thenComparing(Map.Entry::getKey))
                .map(e -> Entry.extension(SkyMenus.icon(Material.BOOK, sky.roleName(p, e.getKey()),
                                sky.text(p, "menus.assign", name, e.getValue().priority())),
                        click -> sky.commands.run(p, "role", target + " " + e.getKey()))).toList(), data.id);
    }

    void inbox(Player p) {
        menus.liveList(p, sky.text(p, "menus.inbox"), () -> {
            List<Entry> entries = new ArrayList<>();
            for (var id : sky.team.inbox(p.getUniqueId())) {
                var island = sky.island(id);
                if (island != null) {
                    entries.add(Entry.extension(SkyMenus.icon(Material.PAPER, island.name(), sky.text(p, "menus.reply")),
                            click -> sky.commands.run(p, click.action() == MenuClick.Action.RIGHT ? "deny" : "accept", id.toString())));
                }
            }
            return entries;
        }, null);
    }

    void people(Player p, String tab) {
        UUID islandId = sky.commands.island(p).id();
        menus.liveSlicedList(p, sky.text(p, "menus.people"),
                (ctx, offset, limit) -> buildPeoplePaged(p, islandId, tab, offset, limit), islandId);
    }

    private ViewDataSource.PageResult buildPeoplePaged(Player p, UUID islandId, String tab, int offset, int limit) {
        var data = sky.repo.cached(islandId);
        if (data == null) return ViewDataSource.PageResult.EMPTY;
        return ViewDataSource.mapPage(collectPeopleIds(data, tab), offset, limit, id -> buildPersonEntry(p, data, id, tab));
    }

    private List<UUID> collectPeopleIds(IslandData data, String tab) {
        if ("bans".equals(tab)) return new ArrayList<>(data.bans);
        if ("coop".equals(tab)) return new ArrayList<>(data.coops.keySet());
        if ("visitors".equals(tab)) {
            List<UUID> visitors = new ArrayList<>();
            for (UUID id : sky.repo.directory.onlinePlayersOnIsland(data.id)) {
                if (!data.members.containsKey(id) && !data.coop(id)) visitors.add(id);
            }
            return visitors;
        }
        return new ArrayList<>(data.members.keySet());
    }

    private Entry buildPersonEntry(Player p, IslandData data, UUID id, String tab) {
        return switch (tab) {
            case "bans" -> head(id, sky.text(p, "menus.unban"), c -> sky.commands.run(p, "unban", id.toString()));
            case "coop" -> buildCoopEntry(p, data, id);
            case "visitors" -> head(id, sky.text(p, "menus.expel"), c ->
                    sky.commands.run(p, c.action() == MenuClick.Action.RIGHT ? "ban" : "expel", id.toString()));
            default -> buildMemberEntry(p, data, id);
        };
    }

    private Entry buildCoopEntry(Player p, IslandData data, UUID id) {
        String role = sky.roleName(p, data.coops.get(id).role());
        return head(id, sky.text(p, "menus.uncoop", role), c -> sky.commands.run(p, "uncoop", id.toString()));
    }

    private Entry buildMemberEntry(Player p, IslandData data, UUID id) {
        boolean protectedTarget = id.equals(p.getUniqueId()) || id.equals(data.owner);
        String role = sky.roleName(p, data.members.get(id).role());
        String lore = protectedTarget ? role : sky.text(p, "menus.roles", role);
        return head(id, lore, c -> onMemberClick(p, id, protectedTarget, c));
    }

    private void onMemberClick(Player p, UUID id, boolean protectedTarget, MenuClick c) {
        if (protectedTarget) return;
        if (c.isShiftClick()) sky.commands.run(p, c.action() == MenuClick.Action.RIGHT ? "ban" : "kick", id.toString());
        else if (c.action() == MenuClick.Action.RIGHT) sky.commands.run(p, "expert", id.toString());
        else if (c.action() == MenuClick.Action.LEFT) sky.commands.run(p, "role", id.toString());
    }

    void homes(Player p) {
        var data = sky.commands.require(p, "");
        menus.liveList(p, sky.text(p, "menus.homes"), () -> {
            var current = sky.repo.cached(data.id);
            if (current == null) return List.of();
            var entries = new ArrayList<Entry>();
            String primary = current.meta.getOrDefault("primary", "main");
            current.homes.forEach((name, h) -> {
                String text = "main".equals(name) ? sky.text(p, "main-home") : name;
                if (name.equals(primary)) text = sky.text(p, "primary-label", text);
                String worldLabel = sky.skyWorlds.label(p, h.world());
                String coords = sky.text(p, "menus.home-coords", worldLabel,
                        (int) Math.floor(h.x()), (int) Math.floor(h.y()), (int) Math.floor(h.z()));
                entries.add(Entry.extension(SkyMenus.icon(Material.ENDER_PEARL, text, sky.text(p, "menus.home", coords)),
                        click -> sky.commands.run(p, click.action() == MenuClick.Action.RIGHT ? "homeedit" : "go", name)));
            });
            entries.add(Entry.extension(SkyMenus.icon(Material.COMPASS, sky.text(p, "menus.add"), sky.text(p, "menus.create")),
                    click -> menus.open(p, "addhome")));
            return entries;
        }, data.id);
    }

    void snapshots(Player p) {
        var island = sky.commands.island(p);
        menus.liveAsyncList(p, sky.text(p, "menus.snapshots"),
                ViewDataSource.async((ctx, offset, limit) -> sky.snapshots.listMeta(island.id()).thenCompose(metas ->
                        sky.plugin.scheduler().supplyOnEntity(p, () -> {
                            Island current = sky.island(island.id());
                            if (current == null) return ViewDataSource.PageResult.EMPTY;
                            boolean owner = current.owner().equals(p.getUniqueId());
                            boolean restore = owner && p.hasPermission("aethersky.rollback");
                            boolean capture = owner && p.hasPermission("aethersky.snapshot");
                            return ViewDataSource.mapPage(metas, offset, limit, capture ? () ->
                                    Entry.extension(SkyMenus.icon(Material.CLOCK, sky.text(p, "menus.capture"), sky.text(p, "menus.all")),
                                            c -> sky.commands.run(p, "snapshot", "")) : null,
                                    meta -> snapshotEntry(p, meta, restore));
                        }))), island.id());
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
            if (restore) sky.commands.run(p, "rollback", meta.id());
        });
    }
}
