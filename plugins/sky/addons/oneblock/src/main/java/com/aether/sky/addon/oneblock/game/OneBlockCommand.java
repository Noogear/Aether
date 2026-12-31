package com.aether.sky.addon.oneblock.game;

import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockServices.Kind;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.BOSS;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.PAYOUT;

/** Public command vocabulary in suggestion order. Internal actions have no implicit command. */
public enum OneBlockCommand {
    BOOKS, HELP, BOARD, MENU(null, 0, 1), PREVIEW, USE, CATALOG,
    REBIRTH(Action.REBIRTH, 0, 1), CLAIM(Action.CLAIM, 0, 0),
    PATH(Action.PATH, 1, 1), COMPASS(Action.COMPASS, 1, 1),
    FRAME, UNFRAME, CONTRIBUTE(Action.CONTRIBUTE, 1, 1), MARKET(null, 0, 1),
    SELL(Action.SELL, 2, 2), BUY(Action.BUY, 2, 2), CANCEL(Action.CANCEL, 1, 1),
    COLLECT(Action.COLLECT, 0, 0), WITHDRAW(Action.WITHDRAW, 1, 1),
    RESUME, ABANDON(Action.ABANDON, 0, 0), ASSIST;

    private static final List<OneBlockCommand> ORDER = List.of(values());
    private static final Map<String, OneBlockCommand> BY_NAME = ORDER.stream()
            .collect(Collectors.toUnmodifiableMap(c -> c.id, c -> c));

    public final String id = name().toLowerCase(Locale.ROOT);
    private final @Nullable Action action;
    private final int min;
    private final int max;

    OneBlockCommand() { this(null, 0, 0); }

    OneBlockCommand(@Nullable Action action, int min, int max) {
        this.action = action;
        this.min = min;
        this.max = max;
    }

    public static @Nullable OneBlockCommand find(String key) { return BY_NAME.get(key); }

    public static List<String> allowed(OneBlockPack rules) {
        return ORDER.stream().filter(c -> c.visible(rules)).map(c -> c.id).toList();
    }

    private boolean visible(OneBlockPack rules) {
        return switch (this) {
            case BOOKS, HELP, BOARD -> true;
            case MENU -> rules.on(Kind.MENU);
            case PREVIEW -> rules.on(Kind.PREVIEW);
            case USE, CATALOG -> !rules.entries.isEmpty();
            case REBIRTH -> rules.tracks.enabled;
            case CLAIM -> rules.tracks.enabled || !rules.mechanics.encounters.isEmpty();
            case PATH, COMPASS -> rules.route.offers > 0;
            case FRAME, UNFRAME, CONTRIBUTE -> rules.on(Kind.GATE);
            case MARKET, SELL, BUY, CANCEL, COLLECT -> rules.on(Kind.MARKET);
            case WITHDRAW -> rules.on(Kind.BRIDGE);
            case RESUME, ABANDON -> !rules.expeditions.dungeons.isEmpty();
            case ASSIST -> !rules.expeditions.dungeons.isEmpty() && rules.on(Kind.ASSIST);
        };
    }

    public boolean accessible(OneBlockGame game, int arguments) {
        if (utility() && !accepts(arguments)) return false;
        if (game.rules.commands.contains(id)) return switch (this) {
            case MENU -> game.on(Kind.MENU);
            case PREVIEW -> game.on(Kind.PREVIEW);
            case FRAME, CONTRIBUTE -> game.on(Kind.GATE);
            case ASSIST -> game.on(Kind.ASSIST);
            default -> true;
        };
        // 服务关闭后仍要能取回原有资产或退出已付费的挑战。
        return switch (this) {
            case WITHDRAW -> game.get(PAYOUT) != 0;
            case ABANDON, RESUME -> game.get(BOSS) != 0;
            case MARKET, CANCEL, COLLECT -> true;
            default -> false;
        };
    }

    public boolean utility() { return action == null && this != USE && this != BOARD; }

    public boolean accepts(int count) {
        return count >= min && count <= max;
    }

    public static @Nullable Choice choice(Map<String, OneBlockEntries.Entry> entries, String[] parts, Role role) {
        var cmd = parts.length == 0 ? null : find(parts[0]);
        if (cmd == USE) return OneBlockEntries.parse(entries, parts, role);
        if (cmd == null || cmd.action == null || !cmd.accepts(parts.length - 1)) return null;
        return arguments(parts, role, cmd.action);
    }

    private static @Nullable Choice arguments(String[] parts, Role role, Action action) {
        if (action == Action.CANCEL || action == Action.WITHDRAW) {
            return new Choice(action, 0, Long.parseLong(parts[1]), role);
        }
        if (action == Action.BUY) return new Choice(action, Integer.parseInt(parts[2]), Long.parseLong(parts[1]), role);
        int count = parts.length < 2 ? 0 : Integer.parseInt(parts[1]);
        long value = parts.length < 3 ? 0 : Long.parseLong(parts[2]);
        if (count < 0 || value < 0) return null;
        return new Choice(action, count, value, role);
    }
}
