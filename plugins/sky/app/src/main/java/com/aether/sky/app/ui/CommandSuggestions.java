package com.aether.sky.app.ui;

import java.util.Map;
import org.bukkit.command.CommandSender;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.permission.IslandPolicy;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.app.runtime.SkyRuntime;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.ToIntFunction;

record CommandSuggestions(SkyRuntime sky) {
    private static final Map<String, List<String>> ADMIN_FIRST = Map.of(
            "purge", List.of("protect"), "snapshot", List.of("create", "list", "restore", "delete"));
    private static final Map<String, List<String>> ADMIN_ACTIONS = Map.of(
            "delete", List.of("hard"), "home", List.of("list", "set", "delete"),
            "role", List.of("list", "create", "delete", "assign", "set"),
            "meta", List.of("list", "get", "set", "remove"), "coop", List.of("list", "add", "remove"),
            "guest", List.of("set"), "member", List.of("set"));
    private static final Map<String, List<String>> ADMIN_PLAYER_ACTIONS = Map.of(
            "role", List.of("assign"), "coop", List.of("add", "remove"), "member", List.of("set"));
    private static final Set<String> PERMISSIONS = Set.of("flag", "expert", "copyworld", "deltemplate",
            "renametemplate", "templateprio", "templateedit", "preset", "access");
    private static final List<String> STATES = List.of("inherit", "allow", "deny");

    static List<String> help(String input, List<String> categories, int pageSize, ToIntFunction<String> count) {
        int space = input.indexOf(' ');
        String group = space < 0 ? "" : input.substring(0, space);
        int start = input.lastIndexOf(' ') + 1;
        if (space >= 0 && (!categories.contains(group) || !input.substring(space, start).isBlank())) return List.of();
        var values = new ArrayList<String>();
        if (space < 0) values.addAll(categories);
        String prefix = input.substring(0, start);
        int pages = Math.max(1, Math.ceilDiv(count.applyAsInt(group), pageSize));
        for (int page = 1; page <= pages; page++) values.add(prefix + page);
        return values;
    }

    List<String> forBranch(Player p, String name, String input, Function<Player, List<String>> fallback) {
        boolean assignment = "coop".equals(name) || "assign".equals(name);
        if (!assignment && !PERMISSIONS.contains(name)) return fallback.apply(p);
        String[] parts = input.split(" +", -1);
        if (assignment && parts.length == 1) {
            var names = new ArrayList<>(fallback.apply(p));
            if ("coop".equals(name)) names.add("policy");
            return names;
        }
        UUID actor = p.getUniqueId();
        var data = editableIsland(actor, assignment ? name : "permissions");
        if (data == null) return List.of();
        String world = sky.worldDirectory.canonicalKey(p.getWorld());
        var state = sky.flags.requireLive();
        var policy = state.policy(world == null ? sky.primaryWorld() : world);
        var values = values(name, parts, actor, data, policy, state.dimensions());
        return prefixed(input, values);
    }

    static List<String> prefixed(String input, List<String> values) {
        if (values.isEmpty()) return values;
        String prefix = input.substring(0, input.lastIndexOf(' ') + 1);
        return prefix.isEmpty() ? values : values.stream().map(prefix::concat).toList();
    }

    List<String> admin(CommandSender sender, String branch, String input) {
        String[] a = input.split(" +", -1);
        int pos = a.length - 1;
        if (adminPlayer(branch, a)) {
            return prefixed(input, sky.plugin.get(PlayerVisibilityService.class).visibleNames(sender));
        }
        if (pos == 1 && ("create".equals(branch) || "reset".equals(branch))) {
            return prefixed(input, sky.blueprints.options().stream().map(b -> b.id()).toList());
        }
        var state = sky.flags.requireLive();
        return prefixed(input, adminValues(branch, a, state.policy(sky.primaryWorld()), state.dimensions()));
    }

    static boolean adminPlayer(String branch, String[] a) {
        if (a.length == 1) return !ADMIN_FIRST.containsKey(branch);
        if (a.length == 2) return AdminIslands.ROSTER.contains(branch) || "snapshot".equals(branch)
                || "purge".equals(branch) && "protect".equals(a[0]);
        return a.length == 3 && ADMIN_PLAYER_ACTIONS.getOrDefault(branch, List.of()).contains(a[1]);
    }

    static List<String> adminValues(String branch, String[] a, IslandPolicy policy, List<String> worlds) {
        int pos = a.length - 1;
        if (pos == 0) return ADMIN_FIRST.getOrDefault(branch, List.of());
        if ("setting".equals(branch)) return adminFlags(policy, TargetScope.RULE, pos - 1, worlds);
        if (pos == 1) return "open".equals(branch) || "lock".equals(branch) ? worlds : ADMIN_ACTIONS.getOrDefault(branch, List.of());
        if ("purge".equals(branch) && pos == 2 && "protect".equals(a[0])) return List.of("on", "off");
        if (!"set".equals(a[1])) return List.of();
        return switch (branch) {
            case "role" -> adminFlags(policy, TargetScope.TEMPLATE, pos - 3, worlds);
            case "member" -> adminFlags(policy, TargetScope.MEMBER, pos - 3, worlds);
            case "guest" -> adminFlags(policy, TargetScope.VISITOR, pos - 2, worlds);
            default -> List.of();
        };
    }

    private static List<String> adminFlags(IslandPolicy policy, TargetScope kind, int index, List<String> worlds) {
        return switch (index) {
            case 0 -> editableFlags(policy, kind);
            case 1 -> STATES;
            case 2 -> worlds;
            default -> List.of();
        };
    }

    private @Nullable IslandData editableIsland(UUID actor, String permission) {
        var island = sky.member(actor);
        if (island == null) return null;
        var entry = sky.repository().directory.entry(island.id());
        if (entry == null || entry.frozen() || !entry.access().members().contains(actor)
                || !entry.access().allowedIsland(actor, permission)) return null;
        return entry.hot();
    }

    static List<String> values(String name, String[] parts, UUID actor, IslandData data,
                               IslandPolicy policy, List<String> worlds) {
        int index = parts.length - 1;
        if ("coop".equals(name)) {
            if (index != 3 || "policy".equals(parts[0])) return coopOptions(parts);
            if ("+30m".equals(parts[1])) return List.of();
            return targets(name, actor, data, false);
        }
        if ("assign".equals(name)) return index == 1 ? targets(name, actor, data, false) : List.of();
        if (dimension(name, index)) return worlds;
        if (index == 0) return first(name, actor, data, policy);
        if ("copyworld".equals(name) && index == 2) return targets(name, actor, data, false);
        if ("flag".equals(name)) return flags(index, parts[0], data, actor, policy);
        return List.of();
    }

    private static List<String> first(String name, UUID actor, IslandData data, IslandPolicy policy) {
        return switch (name) {
            case "preset" -> List.copyOf(policy.world().seed().presets().keySet());
            case "access" -> List.of("visitors");
            case "expert" -> targets(name, actor, data, true);
            default -> targets(name, actor, data, false);
        };
    }

    static List<String> coopOptions(String[] parts) {
        if (parts[0].equals("policy")) {
            return switch (parts.length) {
                case 2 -> List.of("owner", "team", "notify");
                case 3 -> List.of("on", "off", "default");
                default -> List.of();
            };
        }
        return switch (parts.length) {
            case 2 -> List.of("30m", "1h", "0", "+30m");
            case 3 -> "+30m".equals(parts[1]) ? List.of() : List.of("true", "false");
            default -> List.of();
        };
    }

    private static List<String> flags(int index, String target, IslandData data, UUID actor, IslandPolicy policy) {
        if (index != 1 && index != 2) return List.of();
        var kind = scope(target, data, actor);
        if (kind == null) return List.of();
        return index == 2 ? STATES : editableFlags(policy, kind);
    }

    private static List<String> editableFlags(IslandPolicy policy, TargetScope kind) {
        var values = new ArrayList<String>();
        for (var flag : policy.visible(kind).flags()) if (policy.editable(kind, flag)) values.add(flag.key());
        return values;
    }

    private static @Nullable TargetScope scope(String target, IslandData data, UUID actor) {
        if (PermissionCommands.editable(data, actor, target, null)) {
            return switch (target) {
                case "rule" -> TargetScope.RULE;
                case "visitor" -> TargetScope.VISITOR;
                default -> TargetScope.TEMPLATE;
            };
        }
        if (target.length() != 36) return null;
        try {
            return PermissionCommands.editable(data, actor, target, UUID.fromString(target)) ? TargetScope.MEMBER : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static List<String> targets(String name, UUID actor, IslandData data, boolean readable) {
        var values = new ArrayList<String>();
        boolean custom = "deltemplate".equals(name) || "renametemplate".equals(name);
        for (String key : data.templates().keySet()) {
            if (custom && PermissionTemplate.reserved(key)) continue;
            if (readable || PermissionCommands.editable(data, actor, key, null)) values.add(key);
        }
        if ("flag".equals(name) || "expert".equals(name)) values.addAll(List.of("visitor", "rule"));
        return values;
    }

    private static boolean dimension(String name, int index) {
        return switch (name) {
            case "expert", "access", "preset" -> index == 1;
            case "copyworld" -> index == 1 || index == 3;
            case "flag" -> index == 3;
            default -> false;
        };
    }
}
