package com.aether.sky.addon.oneblock.game;

import com.aether.sky.addon.oneblock.rules.OneBlockMechanics;
import com.aether.sky.addon.oneblock.rules.OneBlockMode;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards;
import com.aether.sky.addon.oneblock.rules.OneBlockUpgrade;
import com.aether.sky.addon.oneblock.runtime.OneBlockBreakSettler;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

/** Only resolved choices reach execution. Presentation and confirmation use the same target. */
public final class OneBlockActions {
    private OneBlockActions() {}

    public static boolean allowed(OneBlockGame j, Choice c) {
        if (!c.id().isEmpty()) return available(j, c);
        return c.action().enabled(j.rules);
    }

    private static boolean available(OneBlockGame j, Choice c) {
        if (!c.action().enabled(j.rules)) return false;
        var m = j.rules.mechanics;
        String id = c.id();
        return switch (c.action()) {
            case UPGRADE -> (m.upgrades.containsKey(id) && c.amount() == 0)
                    || (m.recipes.containsKey(id) && c.amount() >= 1);
            case STATE -> stateAvailable(j, m, id, c);
            case BURST -> {
                var mode = m.modes.get(id);
                yield mode != null && mode.billed() && c.amount() <= mode.maximum(j.frame);
            }
            case EVENT -> {
                var ev = m.encounters.get(id);
                yield ev != null && ev.pool() != null;
            }
            case CHALLENGE -> {
                var card = j.rules.expeditions.findById(id);
                yield card != null && (c.amount() == 0 || card.boost() != null);
            }
            default -> false;
        };
    }

    private static boolean stateAvailable(OneBlockGame j, OneBlockMechanics m, String id, Choice c) {
        if (m.modifiers.containsKey(id)) return c.amount() >= 1 && c.value() == 0;
        var mode = m.modes.get(id);
        return mode != null && c.amount() <= mode.maximum(j.frame) && (mode.billed() || c.value() == 0);
    }

    public static boolean apply(OneBlockGame j, Choice c) {
        if (!available(j, c)) return false;
        var m = j.rules.mechanics;
        String id = c.id();
        boolean result = switch (c.action()) {
            case UPGRADE -> m.upgrades.containsKey(id)
                    ? m.upgrades.get(id).apply(j)
                    : m.recipes.get(id).apply(j, c.amount());
            case STATE -> m.modifiers.containsKey(id)
                    ? m.modifiers.get(id).buy(j, c.amount())
                    : m.modes.get(id).select(j, c.amount(), c.value(), false);
            case BURST -> m.modes.get(id).select(j, c.amount(), c.value(), true);
            case EVENT -> m.encounters.get(id).gamble(j);
            case CHALLENGE -> j.rules.expeditions.findById(id).enter(j, c);
            default -> false;
        };
        if (j.rules.symbols.debug.contains(id)) OneBlockBreakSettler.LOG.info(
                "[OneBlock Debug] action={} id={} player={} accepted={}", c.action(), id, j.player, result);
        return result;
    }

    public static String quote(OneBlockGame j, Choice c) {
        var m = j.rules.mechanics;
        String id = c.id();
        j.frame.level = Math.max(1, c.amount());
        return c.action().name() + " " + id + (c.amount() > 0 ? " × " + c.amount() : "") + " · " + switch (c.action()) {
            case UPGRADE -> m.upgrades.containsKey(id)
                    ? upgrade(j, m.upgrades.get(id))
                    : OneBlockRewards.quote(j.frame, m.recipes.get(id).prices());
            case STATE -> m.modifiers.containsKey(id)
                    ? OneBlockRewards.quote(j.frame, m.modifiers.get(id).cost())
                    : mode(j, m.modes.get(id), c);
            case BURST -> mode(j, m.modes.get(id), c);
            case EVENT -> {
                var pool = m.encounters.get(id).pool();
                yield OneBlockRewards.quote(j.frame, pool.prices()) + " · " + Math.round(100 * pool.win().chance(j.frame)) + "%";
            }
            case CHALLENGE -> j.rules.expeditions.findById(id).quote(j, c.amount());
            default -> throw new IllegalArgumentException(id);
        };
    }

    public static String upgrade(OneBlockGame j, OneBlockUpgrade upgrade) {
        var frame = upgrade.context(j);
        if (frame.level >= upgrade.limit(frame)) return "MAX " + frame.level;
        return "Lv." + (frame.level + 1) + " · " + OneBlockRewards.quote(frame, upgrade.prices())
                + " · " + Math.round(100 * upgrade.chance(frame)) + "%";
    }

    private static String mode(OneBlockGame j, OneBlockMode mode, Choice c) {
        if (!mode.billed()) return "Lv." + c.amount();
        return "Lv." + c.amount() + " · " + mode.currency().name() + " " + mode.price(j, c.amount(), false)
                + " / " + mode.price(j, c.amount(), true) + " · ≤ " + c.value();
    }

    public static List<String> catalog(OneBlockGame j) {
        var lines = new ArrayList<String>();
        balances(j, lines);
        j.rules.entries.forEach((key, entry) -> {
            var upgrade = j.rules.mechanics.upgrades.get(entry.id());
            String detail = upgrade == null ? "" : " · " + upgrade(j, upgrade);
            lines.add(OneBlockCommand.USE.id + " " + key.replace('.', ' ') + entry.usage() + detail);
        });
        return lines;
    }

    public static void balances(OneBlockGame j, List<String> lines) {
        var balances = new StringJoiner(" · ");
        for (var asset : j.rules.symbols.assets.values()) {
            if (asset.active() && !asset.shared() && !asset.counter() && asset.balance(j) > 0) {
                balances.add(asset.caption() + " × " + asset.balance(j));
            }
        }
        if (balances.length() > 0) lines.add(balances.toString());
    }
}
