package com.aether.sky.addon.oneblock.game;

import com.aether.sky.addon.oneblock.pack.OneBlockCatalog;
import com.aether.sky.addon.oneblock.pack.OneBlockComposition;
import com.aether.core.config.YamlSection;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import org.jspecify.annotations.Nullable;

import java.util.Map;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;

/** Entries use the same island membership, quotation, pending-operation and commit path as menu actions. */
public final class OneBlockEntries {
    private OneBlockEntries() {}

    /** Internal OneBlock record {@code Entry}. */
    public record Entry(Action action, String id, String argument, int min, int max) {
        public @Nullable Choice parse(String[] args, Role role) {
            boolean fixed = argument.isEmpty() || action == Action.CHALLENGE && args.length == 3;
            if (args.length != (fixed ? 3 : budget() ? 5 : 4)) return null;
            int count = fixed ? min : Integer.parseInt(args[3]);
            long amount = budget() ? Long.parseLong(args[4]) : 0;
            return count < min || count > max || amount < 0 ? null : new Choice(action, count, amount, role, id);
        }

        public boolean budget() {
            return action == Action.BURST || action == Action.STATE && argument.equals("tier");
        }

        public String usage() {
            if (argument.isEmpty()) return "";
            return " <" + argument + " " + min + "~" + max + ">" + (budget() ? " <budget>" : "");
        }
    }

    public static @Nullable Choice parse(Map<String, Entry> entries, String[] args, Role role) {
        if (args.length < 3) return null;
        var entry = entries.get(args[1] + "." + args[2]);
        return entry == null ? null : entry.parse(args, role);
    }

    private record Port(Action action, String argument, int min, int max) {}

    private static final Port ENTER = new Port(Action.CHALLENGE, "boost", 0, 1);
    private static final Map<String, Port> PORTS = Map.ofEntries(
            Map.entry("level.buy", new Port(Action.UPGRADE, "", 0, 0)),
            Map.entry("recipe.buy", new Port(Action.UPGRADE, "count", 1, 1)),
            Map.entry("timed.buy", new Port(Action.STATE, "count", 1, 10000)),
            Map.entry("random.gamble", new Port(Action.EVENT, "", 0, 0)),
            Map.entry("realm.enter", ENTER), Map.entry("dungeon.enter", ENTER),
            Map.entry("per-run.set", new Port(Action.STATE, "level", 0, 64)),
            Map.entry("per-block.set", new Port(Action.STATE, "tier", 0, 64)),
            Map.entry("per-block.burst", new Port(Action.BURST, "tier", 0, 64)));

    public static Entry host(OneBlockComposition.Instance host, String to, YamlSection row) {
        keys(row, "to", "access", "enabled");
        member(row);
        String key = host.type() + "." + to.substring(to.lastIndexOf('.') + 1);
        var port = PORTS.get(key);
        if (port == null) throw error(row, "to", "未知宿主输入 " + key);
        if (port.action == Action.EVENT && !host.body().contains("gamble")) throw error(row, "to", "未声明加注");
        if (key.equals("timed.buy") && !host.body().contains("cost")) throw error(row, "to", "限时状态未配置购买费用");
        int max = key.equals("recipe.buy") ? host.body().intValue("cap", 1) : port.max;
        return new Entry(port.action, host.name(), port.argument, port.min, max);
    }

    private static void member(YamlSection row) {
        if (!text(row, "access").equals("island-member")) throw error(row, "access", "仅允许岛屿成员");
    }

    public static Entry compile(String id, YamlSection row) {
        keys(row, "to", "access", "fields", "args", "enabled", "when");
        member(row);
        mappings(row, "fields", "args");
        var fields = row.section("fields");
        if (fields.isEmpty()) return new Entry(Action.UPGRADE, id, "", 1, 1);
        if (fields.keys().size() != 1) throw error(fields, "", "命令入口只接收一个有界正整数");
        String key = OneBlockCatalog.identifier(fields, fields.keys().iterator().next());
        var schema = fields.section(key);
        keys(schema, "type", "min", "max");
        if (!text(schema, "type").equals("int")) throw error(fields, key, "需要 int");
        int min = number(schema, "min", 1, 100000);
        return new Entry(Action.UPGRADE, id, key, min, number(schema, "max", min, 100000));
    }
}
