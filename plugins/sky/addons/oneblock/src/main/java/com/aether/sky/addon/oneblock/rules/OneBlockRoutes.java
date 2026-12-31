package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlSection;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig;

import java.util.Arrays;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockServices.optional;

/** Internal OneBlock class {@code OneBlockRoutes}. */
public final class OneBlockRoutes {
    /** Internal OneBlock record {@code Track}. */
    public record Track(int[] phases, int span, int earlySpan, double tail, Expr<Frame> fusion, int shift, int period) {
        public int segment(long progress, long quota) {
            long boundary = (long) (quota * (1 - tail));
            if (progress >= boundary) return phases.length - 1;
            return (int) (progress * (phases.length - (tail > 0 ? 1 : 0)) / boundary);
        }
    }
    private final OneBlockConfig.PhaseCatalog catalog;
    private final Track[] tracks = new Track[Role.values().length];
    private final int[] candidates;
    private final int[] ends;
    private final int[] sequence;
    private final Expr<Frame> choice, home, compass;
    private final int pivot, grace, spacing;
    public final int offers;

    public OneBlockRoutes(OneBlockPack rules, OneBlockExpressions math, java.util.Map<Role, YamlSection> worlds) {
        catalog = rules.phases;
        for (var role : Role.values()) {
            var row = worlds.getOrDefault(role, YamlSection.EMPTY);
            tracks[role.ordinal()] = track(role, row, math);
        }
        var row = worlds.getOrDefault(Role.OVERWORLD, YamlSection.EMPTY);
        candidates = ids(OneBlockContent.ids(row, "candidates").toArray(String[]::new));
        if (Arrays.stream(candidates).distinct().count() != candidates.length) throw error(row, "candidates", "重复候选项");
        offers = optional(row, "offers", 1, candidates.length, candidates.length);
        grace = optional(row.section("choice"), "grace", 0, 1000000, 0);
        spacing = optional(row.section("compass"), "spacing", 1, 1024, Math.max(1, offers));
        choice = gateWhen(row, "choice", math, GAME);
        home = gateWhen(row, "home", math, GAME);
        compass = gateWhen(row, "compass", math, GAME);
        var opening = OneBlockRewards.list(row, "opening");
        ends = new int[opening.size()];
        sequence = new int[ends.length];
        int first = -1;
        for (int i = 0; i < ends.length; i++) {
            var segment = opening.get(i);
            keys(segment, "kind", "target", "blocks");
            String kind = text(segment, "kind");
            sequence[i] = switch (kind) {
                case "pick" -> -number(segment, "target", 1, offers);
                case "phase" -> catalog.index(text(segment, "target"));
                default -> throw error(segment, "kind", "opening.kind 仅支持 phase 或 pick");
            };
            if (sequence[i] < 0 && first < 0) first = i;
            ends[i] = (i == 0 ? 0 : ends[i - 1]) + number(segment, "blocks", 1, 1000000);
        }
        pivot = first;
        if (rules.tracks.enabled && flag(row, "enabled", true) && openingLength() > rules.tracks.primary(0)) throw error(row, "opening", "开局总长超过首轮配额");
    }

    private static Expr<Frame> gateWhen(YamlSection row, String key, OneBlockExpressions math, int allowed) {
        if (!row.contains(key)) return math.compile(row, key, "0", allowed);
        var sec = row.section(key);
        if (key.equals("choice")) keys(sec, "when", "grace");
        else if (key.equals("compass")) keys(sec, "when", "spacing");
        else keys(sec, "when");
        return math.read(sec, "when", allowed);
    }

    private Track track(Role role, YamlSection row, OneBlockExpressions math) {
        mappings(row, "choice", "home", "compass", "fusion");
        switch (role) {
            case OVERWORLD -> typed(row, "quota", "when", "phases", "random-span", "early-span", "final-share",
                    "fusion", "candidates", "offers", "opening", "choice", "home", "compass");
            case NETHER -> typed(row, "quota", "when", "phases", "random-span", "early-span", "final-share", "fusion");
            case END -> typed(row, "quota", "when", "phases", "random-span", "early-span", "final-share", "fusion", "sealed");
        }
        int[] pool = ids(OneBlockContent.ids(row, "phases").toArray(String[]::new));
        if (pool.length == 0) pool = java.util.stream.IntStream.range(0, catalog.phases().size()).toArray();
        double tail = row.contains("final-share") ? field(row, "final-share", com.aether.core.config.YamlCodec.doubleRange(0, 1)) : 0;
        Expr<Frame> fusionWhen = math.compile(row, "fusion", "0", R);
        int fusionOffset = 1;
        if (row.contains("fusion")) {
            var fusion = row.section("fusion");
            keys(fusion, "when", "offset", "period");
            fusionWhen = math.read(fusion, "when", GAME);
            fusionOffset = optional(fusion, "offset", 1, 1024, 1);
        }
        return new Track(pool, optional(row, "random-span", 1, 1000000, 64), optional(row, "early-span", 1, 1000000, 0),
                tail, fusionWhen, fusionOffset, optional(row.section("fusion"), "period", 2, 1024, 2));
    }

    public int openingLength() { return ends.length == 0 ? 0 : ends[ends.length - 1]; }
    public int choiceAt() { return pivot < 1 ? 0 : ends[pivot - 1]; }
    public int secondAt() { return pivot < 0 ? 0 : ends[pivot]; }
    public int startOf(int index) { return index == 0 ? 0 : ends[index - 1]; }
    public int openingSegment(int physical) {
        for (int i = 0; i < ends.length; i++) if (physical < ends[i]) return i;
        return -1;
    }
    public PhaseConfig fixed(int segment) {
        if (segment < 0 || sequence[segment] < 0) throw new IllegalArgumentException("补给要求固定开局段");
        return phase(sequence[segment]);
    }
    public boolean selectable(OneBlockGame j) {
        long position = j.get(OW);
        return pivot >= 0 && j.rank() == 0 && position >= choiceAt() && position <= choiceAt() + grace
                && position < secondAt() && choice.test(j.frame);
    }
    public boolean chooseHome(OneBlockGame j) { return offers > 0 && home.test(j.frame); }
    public boolean compass(OneBlockGame j) { return offers > 0 && compass.test(j.frame); }

    public int[] pool(Role role) { return tracks[role.ordinal()].phases; }
    public int[] ids(String[] names) { return Arrays.stream(names).mapToInt(catalog::index).toArray(); }
    public PhaseConfig phase(int index) { return catalog.phases().get(index); }

    public static int candidate(OneBlockGame j, int choice) {
        int[] pool = j.rules.route.candidates;
        int start = Math.floorMod(j.origin(13), pool.length);
        int stride = j.origin(14) < 0 ? 1 : pool.length - 1;
        return pool[Math.floorMod(start + choice * stride, pool.length)];
    }

    public static int index(OneBlockGame j, Role role, long physical) {
        if (j.inRealm(role)) {
            int[] choices = j.expedition.phases();
            return choices[j.n(STYLE) % choices.length];
        }
        var r = j.rules.route;
        if (role == Role.OVERWORLD && j.rank() == 0 && r.ends.length > 0) return r.opening(j, physical);
        return r.normal(j, role, physical);
    }

    private int normal(OneBlockGame j, Role role, long physical) {
        var track = tracks[role.ordinal()];
        int[] pool = track.phases;
        long progress = j.progress(role);
        long quota = j.rules.tracks.quota(role, j.rank());
        if (quota == 0 && track.earlySpan > 0) return pool[(int) (physical / track.earlySpan % pool.length)];
        if (progress >= quota) return pool[Math.floorMod(j.entropy(physical / track.span), pool.length)];
        int segment = track.segment(progress, quota);
        if (role == Role.OVERWORLD && offers > 0) {
            int selected = preferred(j, segment, pool);
            if (selected >= 0) return selected;
        }
        if (physical % track.period == track.period - 1 && track.fusion.test(j.frame)) return pool[(segment + track.shift) % pool.length];
        return pool[segment];
    }

    private int preferred(OneBlockGame j, int segment, int[] pool) {
        if (j.get(HOME) > 0 && j.rank() == 1) {
            int selected = candidate(j, j.n(HOME) - 1);
            if (segment == 0) return selected;
            if (pool[segment] == selected) return pool[0];
        }
        if (j.get(COMPASS) > 0 && segment % spacing == Math.min(1, spacing - 1) && compass(j)) return candidate(j, j.n(COMPASS) - 1);
        return -1;
    }

    public boolean last(OneBlockGame j, Role role) {
        var t = tracks[role.ordinal()];
        return t.segment(j.progress(role), j.rules.tracks.quota(role, j.rank())) == t.phases.length - 1;
    }

    private int opening(OneBlockGame j, long physical) {
        int i = physical < openingLength() ? openingSegment((int) physical)
                : Math.floorMod(j.entropy(physical / tracks[0].span), ends.length);
        int ref = sequence[i];
        if (ref >= 0) return ref;
        int n = -ref - 1;
        if (n == 0) n = j.n(ROUTE);
        else if (n == j.n(ROUTE)) n = 0;
        return candidate(j, n);
    }

    public static int local(OneBlockGame j, Role role, long physical) {
        var r = j.rules.route;
        if (role != Role.OVERWORLD || j.rank() != 0 || physical >= r.openingLength()) {
            return 1 + (int) (physical % (Integer.MAX_VALUE - 1));
        }
        return (int) physical + 1 - r.startOf(r.openingSegment((int) physical));
    }
}
