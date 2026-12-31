package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlSection;
import com.aether.sky.addon.oneblock.OneBlockExpressions.Expr;
import com.aether.sky.addon.oneblock.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.OneBlockGame.Role;

import java.util.EnumMap;
import java.util.Locale;

import static com.aether.sky.addon.oneblock.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.OneBlockExpressions.*;
import static com.aether.sky.addon.oneblock.OneBlockGame.Role.*;

/** World tracks and cycle progression baked exactly up to tracks.cap (no wasted 0..10000 scans). */
final class OneBlockTracks {
    private static final int MAX_CAP = 10000;
    private final long[] goals;
    private final long[][] quotas;
    private final int[] acts;
    final EnumMap<Role, YamlSection> worlds = new EnumMap<>(Role.class);
    enum StepLock { NONE, OPENING, ROUND }
    final boolean firstAct;
    final StepLock stepLock;
    final boolean enabled;
    final Expr active;
    private final Expr[] gates = new Expr[Role.values().length];
    final int cap;
    final Expr ready;
    final boolean sealed;

    OneBlockTracks(OneBlockContent source, OneBlockExpressions math) {
        YamlSection cycle = YamlSection.EMPTY;
        for (var e : source.all("worlds").entrySet()) {
            var row = e.getValue();
            String kind = text(row, "kind");
            if (kind.equals("cycle")) {
                if (!cycle.isEmpty()) throw error(row, "", "重复轮回轨道");
                cycle = row;
            } else if (worlds.put(parseRole(row, "kind"), row) != null) {
                throw error(row, "kind", "重复世界轨道");
            }
        }
        typed(cycle, "cap", "req-progress", "acts", "when", "first-act", "step-lock");
        firstAct = flag(cycle, "first-act", false);
        stepLock = switch (cycle.string("step-lock", "opening")) {
            case "opening" -> StepLock.OPENING;
            case "round" -> StepLock.ROUND;
            case "none" -> StepLock.NONE;
            default -> throw error(cycle, "step-lock", "须为 opening、round 或 none");
        };
        enabled = !cycle.isEmpty() && flag(cycle, "enabled", true);
        active = math.optional(cycle, "active-when", "1", GAME);
        worlds.forEach((role, row) -> {
            var expr = math.optional(row, "active-when", "1", GAME);
            if (flag(row, "enabled", true)) gates[role.ordinal()] = expr;
        });
        cap = cycle.isEmpty() ? 0 : number(cycle, "cap", 1, MAX_CAP);
        ready = math.optional(cycle, "when", "1", GAME);
        var end = worlds.getOrDefault(END, YamlSection.EMPTY);
        sealed = flag(end, "sealed", false) && flag(end, "enabled", true);
        int size = cap + 1;
        goals = new long[size];
        acts = new int[size];
        quotas = new long[Role.values().length][size];
        bake(cycle, math);
        worlds.values().removeIf(row -> !flag(row, "enabled", true));
    }

    private void bake(YamlSection y, OneBlockExpressions math) {
        var goal = math.optional(y, "req-progress", "1", R);
        var count = math.optional(y, "acts", "1", R);
        var f = new Frame(null);
        for (int i = 0; i < goals.length; i++) {
            f.rank = i;
            goals[i] = f.required = goal.amount(f);
            long n = count.amount(f);
            if (n < 1 || n > 128 || goals[i] < 1 || goals[i] > 10000000000L) {
                throw error(y, "req-progress", "门槛或幕数越界 R" + i);
            }
            acts[i] = (int) n;
        }
        worlds.forEach((role, row) -> quota(role, row, math));
        for (int i = 0; i < goals.length; i++) {
            if (primary(i) + nether(i) + quota(END, i) > goals[i] || sealed && quota(END, i) != 0) {
                throw error(y, "req-progress", "必经进度无法收敛 R" + i);
            }
        }
    }

    private void quota(Role role, YamlSection row, OneBlockExpressions math) {
        var must = math.optional(row, "when", "1", R);
        var amount = math.optional(row, "quota", "0", R | GOAL);
        boolean use = enabled && flag(row, "enabled", true);
        var f = new Frame(null);
        for (int i = 0; i < goals.length; i++) {
            f.rank = i;
            f.required = goals[i];
            long n = must.test(f) ? amount.amount(f) : 0;
            quotas[role.ordinal()][i] = use ? n : 0;
        }
    }

    static Role parseRole(YamlSection y, String key) {
        String raw = text(y, key);
        for (Role r : Role.values()) {
            if (r.name().toLowerCase(Locale.ROOT).equals(raw)) return r;
        }
        throw error(y, key, "世界仅支持小写 overworld、nether、end: " + raw);
    }

    boolean conditional() {
        if (active.inputs() != 0) return true;
        for (var guard : gates) if (guard != null && guard.inputs() != 0) return true;
        return false;
    }

    private int clampRank(int rank) { return Math.clamp(rank, 0, cap); }
    boolean open(Role role) { return role == OVERWORLD || enabled && worlds.containsKey(role); }
    boolean active(Role role, Frame f) {
        var guard = gates[role.ordinal()];
        return guard == null || guard.test(f);
    }

    long goal(int rank) { return goals[clampRank(rank)]; }
    long quota(Role role, int rank) { return quotas[role.ordinal()][clampRank(rank)]; }
    long primary(int rank) { return quota(OVERWORLD, rank); }
    long nether(int rank) { return quota(NETHER, rank); }
    int count(int rank) { return acts[clampRank(rank)]; }
}
