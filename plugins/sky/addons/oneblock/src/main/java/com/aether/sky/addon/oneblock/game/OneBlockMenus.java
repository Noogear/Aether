package com.aether.sky.addon.oneblock.game;

import com.aether.core.config.YamlSection;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.api.SkyService;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Paginated OneBlock menu button compiler and dialog argument builder using declared game entries. */
public final class OneBlockMenus {
    public static final String VIEW = "ob_catalog";
    private static final int SIZE = 10;
    private static final Pattern COMMAND = Pattern.compile("[a-z][a-z0-9_]*( [a-z0-9_]+){0,4}");
    private static final Pattern TRANSLATION_KEY = Pattern.compile("[a-z][a-z0-9_]*:[a-z][a-z0-9_]*");
    private record Button(int order, String title, String action, int inputs, Expr<Frame> visible) {}
    private final java.util.Set<String> repeated = new java.util.HashSet<>();
    private final List<Button> buttons = new ArrayList<>();

    public OneBlockMenus(OneBlockContent source, OneBlockExpressions math, OneBlockPack rules) {
        source.all("buttons").forEach((id, y) -> {
            meta(y, "name", "order", "action", "inputs", "when");
            String command = text(y, "action");
            if (!COMMAND.matcher(command).matches()) throw error(y, "action", "仅允许单方块子命令");
            int inputs = OneBlockServices.optional(y, "inputs", 0, 2, 0);
            Choice parsed = validate(source, command, inputs, y);
            String title = text(y, "name");
            if (TRANSLATION_KEY.matcher(title).matches() && rules.translation(null, title) == null) {
                throw error(y, "name", "缺少包内译文 " + title);
            }
            var button = new Button(OneBlockServices.optional(y, "order", 0, 100000, 0), title, command,
                    inputs, math.optional(y, "when", "1", OneBlockExpressions.GAME));
            if (flag(y, "enabled", true) && available(rules, command, parsed)) buttons.add(button);
        });
        buttons.sort(Comparator.comparingInt(Button::order));
        var seen = new java.util.HashSet<String>();
        for (var button : buttons) if (!seen.add(button.title)) repeated.add(button.title);
        if (buttons.isEmpty()) {
            for (var def : List.of(OneBlockCommand.CATALOG, OneBlockCommand.CLAIM, OneBlockCommand.REBIRTH,
                    OneBlockCommand.BOOKS, OneBlockCommand.HELP)) {
                String cmd = def.id;
                if (rules.commands.contains(cmd)) buttons.add(new Button(0, cmd, cmd, 0, null));
            }
        }
    }

    private static @org.jspecify.annotations.Nullable Choice validate(
            OneBlockContent source, String command, int inputs, YamlSection y
    ) {
        String[] parts = (command + " 1".repeat(inputs)).split(" ");
        if (inputs > 0 && parts.length == inputs + 3 && OneBlockCommand.USE.id.equals(parts[0])) {
            var entry = source.declared.get(parts[1] + "." + parts[2]);
            if (entry != null) parts[3] = Integer.toString(entry.min());
        }
        var cmd = OneBlockCommand.find(parts[0]);
        if (cmd != null && cmd.utility()) {
            if (!cmd.accepts(parts.length - 1)) throw error(y, "action", "参数数量错误");
            return null;
        }
        var c = OneBlockCommand.choice(source.declared, parts, OneBlockGame.Role.OVERWORLD);
        if (c == null) throw error(y, "action", "未知命令或参数数量错误 " + command);
        return c;
    }

    private static boolean available(OneBlockPack rules, String command, @org.jspecify.annotations.Nullable Choice c) {
        String[] parts = command.split(" ");
        if (!rules.commands.contains(parts[0])) return false;
        if (OneBlockCommand.USE.id.equals(parts[0]) && !rules.entries.containsKey(parts[1] + "." + parts[2])) return false;
        if (c == null || c.action() != Action.CHALLENGE || c.amount() == 0) return true;
        var card = rules.expeditions.findById(c.id());
        return card != null && card.boost() != null;
    }

    public static void open(SkyService sky, Player player, OneBlockGame j, String[] parts) {
        int page = parts.length > 1 ? Integer.parseInt(parts[1]) : 1;
        sky.views().open(player, VIEW, args(j, page, player));
    }

    public static Map<String, String> args(OneBlockGame j) { return args(j, 1); }

    public static Map<String, String> args(OneBlockGame j, int requested) { return args(j, requested, null); }

    private String label(Button button, OneBlockPack rules, @org.jspecify.annotations.Nullable Player viewer) {
        var translated = rules.translation(viewer, button.title);
        String label = translated == null ? button.title : com.aether.engine.text.MessageBundle.plain(viewer, translated);
        if (repeated.contains(button.title) && button.action.startsWith(OneBlockCommand.USE.id + " ")) {
            return label + " [" + button.action.split(" ", 3)[1] + "]";
        }
        return label;
    }

    private static Map<String, String> args(OneBlockGame j, int requested, @org.jspecify.annotations.Nullable Player viewer) {
        var fields = new HashMap<String, String>();
        var rules = j.rules;
        rules.symbols.slots.forEach((key, slot) -> fields.put(key, Long.toString(j.read(slot))));
        rules.labels.forEach((key, name) -> fields.put("name." + key, name));
        fields.put("ob_rank", Integer.toString(j.rank()));
        fields.put("ob_total", Long.toString(j.required()));
        fields.put("ob_gained", Long.toString(j.get(PROGRESS)));
        fields.put("ob_due", Long.toString(j.get(DUE)));
        var balances = new ArrayList<String>();
        OneBlockActions.balances(j, balances);
        fields.put("ob_balance", String.join(" · ", balances));
        var visible = rules.menus.buttons.stream().filter(b -> b.visible == null || b.visible.test(j.frame)).toList();
        int pages = Math.max(1, Math.ceilDiv(visible.size(), SIZE));
        int page = Math.clamp(requested, 1, pages);
        fields.put("ob_page", page + "/" + pages);
        fields.put("ob_previous", Integer.toString(page > 1 ? page - 1 : pages));
        fields.put("ob_next", Integer.toString(page < pages ? page + 1 : 1));
        for (int i = 0; i < SIZE; i++) {
            int index = (page - 1) * SIZE + i;
            var b = index < visible.size() ? visible.get(index) : null;
            fields.put("ob_title" + i, b == null ? "" : rules.menus.label(b, rules, viewer));
            fields.put("ob_cmd" + i, b == null ? OneBlockCommand.HELP.id : b.action);
            for (int n = 0; n <= 2; n++) fields.put("ob_show" + i + "_" + n, Boolean.toString(b != null && b.inputs == n));
        }
        return fields;
    }
}
