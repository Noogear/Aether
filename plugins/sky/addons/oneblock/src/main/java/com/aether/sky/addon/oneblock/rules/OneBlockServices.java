package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSection;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockSymbols.Asset;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig;

import java.util.EnumMap;
import java.util.Locale;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.R;

/** Optional system services with strict per-kind whitelists, decimal tax, and unified fx/channel sub-blocks. */
public final class OneBlockServices {
    /** Internal OneBlock enum {@code Kind}. */
    public enum Kind { GATE, MARKET, BRIDGE, POOL, ASSIST, DISPLAY, PREVIEW, HUD, ALERTS, MENU, PITY }
    private final java.util.Map<Kind, YamlSection> active;
    private final EnumMap<Kind, Expr<Frame>> guards = new EnumMap<>(Kind.class);
    public final Gate portal;
    public final Market market;
    public final Economy economy;
    public final Visual visual;
    public final int helpers;
    public final int range;
    public final Expr<Frame> withdrawLimit;

    public OneBlockServices(OneBlockContent source, OneBlockExpressions math, int rankCap) {
        this(select(source, math, rankCap), math, rankCap);
        if (on(Kind.MARKET) || on(Kind.POOL) || on(Kind.BRIDGE)) validateWallet(math);
    }

    private static EnumMap<Kind, YamlSection> select(OneBlockContent source, OneBlockExpressions math, int rankCap) {
        var active = new EnumMap<Kind, YamlSection>(Kind.class);
        for (var y : source.all("services").values()) {
            var kind = parseKind(y);
            if (!flag(y, "enabled", true)) new OneBlockServices(java.util.Map.of(kind, y), math, rankCap);
            else if (active.put(kind, y) != null) throw error(y, "kind", "重复服务 " + kind);
        }
        return active;
    }

    private OneBlockServices(java.util.Map<Kind, YamlSection> rows, OneBlockExpressions math, int rankCap) {
        active = rows;
        active.forEach((kind, y) -> {
            if (y.contains("active-when")) guards.put(kind, math.read(y, "active-when", OneBlockExpressions.GAME));
        });
        portal = new Gate(config(Kind.GATE), math.symbols);
        market = new Market(config(Kind.MARKET));
        economy = new Economy(config(Kind.POOL), math, rankCap);
        visual = new Visual(config(Kind.DISPLAY), config(Kind.HUD), config(Kind.ALERTS), config(Kind.PREVIEW));
        var party = config(Kind.ASSIST);
        typed(party, "helpers", "range");
        helpers = optional(party, "helpers", 0, 3, 0);
        range = optional(party, "range", 1, 32, 6);
        typed(config(Kind.MENU));
        typed(config(Kind.PITY));
        var bridge = config(Kind.BRIDGE);
        typed(bridge, "cap");
        withdrawLimit = math.optional(bridge, "cap", "0", R);
    }

    private static Kind parseKind(YamlSection y) {
        String raw = text(y, "kind");
        for (Kind k : Kind.values()) {
            if (k.name().toLowerCase(Locale.ROOT).equals(raw)) return k;
        }
        throw error(y, "kind", "未知服务类型（须小写）: " + raw);
    }

    private void validateWallet(OneBlockExpressions math) {
        if (math.symbols.assets.values().stream().noneMatch(a -> a.wallet() && a.active())) {
            throw new IllegalArgumentException("市场、税池和提现需要启用一种 wallet 货币");
        }
    }

    private YamlSection config(Kind kind) { return active.getOrDefault(kind, YamlSection.EMPTY); }
    public boolean conditional(Kind kind) {
        var condition = guards.get(kind);
        return condition != null && condition.inputs() != 0;
    }

    public boolean on(Kind kind) { return active.containsKey(kind); }

    public boolean on(Kind kind, OneBlockExpressions.Frame frame) {
        var guard = guards.get(kind);
        return on(kind) && (guard == null || guard.test(frame));
    }

    public static int optional(YamlSection y, String key, int min, int max, int fallback) {
        return y.contains(key) ? number(y, key, min, max) : fallback;
    }

    /** Internal OneBlock class {@code Gate}. */
    public static final class Gate {
        public final int islandRank, required, offsetX, offsetZ;
        public final Asset[] currencies;

        public Gate(YamlSection y, OneBlockSymbols symbols) {
            typed(y, "island-rank", "required", "offset", "accepted");
            islandRank = optional(y, "island-rank", 0, 10000, 0);
            required = optional(y, "required", 1, 1000000, 0);
            int ox = 4;
            int oz = 4;
            mappings(y, "offset");
            if (y.contains("offset")) {
                var off = y.section("offset");
                keys(off, "x", "z");
                ox = number(off, "x", -64, 64);
                oz = number(off, "z", -64, 64);
            }
            offsetX = ox;
            offsetZ = oz;
            if (Math.max(Math.abs(offsetX), Math.abs(offsetZ)) <= 2) throw error(y, "offset", "门框与锚点重叠");
            var ids = ids(y, "accepted");
            currencies = ids.stream().distinct().map(id -> symbols.personalCurrency(y, id)).toArray(Asset[]::new);
            if (!y.isEmpty() && (required == 0 || currencies.length == 0 || currencies.length != ids.size())) {
                throw error(y, "accepted", "门框需要唯一且有效的捐献清单和正数量");
            }
            for (var a : currencies) if (flag(y, "enabled", true) && !a.active() || a.slot() < 0) throw error(y, a.id(), "门框要求已启用的永久货币");
        }

        public boolean contribute(OneBlockGame j, int count) {
            if (count < 1 || count > required) return false;
            long left = count;
            for (var a : currencies) left -= Math.min(left, a.balance(j));
            if (left > 0) return false;
            left = count;
            for (var a : currencies) {
                long amount = Math.min(left, a.balance(j));
                if (!a.pay(j, amount)) throw new IllegalStateException("Invalid contribution");
                left -= amount;
            }
            return true;
        }
    }

    /** Internal OneBlock class {@code Economy}. */
    public static final class Economy {
        public final int taxBps;
        public final Expr<Frame> when, jackpotChance;

        public Economy(YamlSection y, OneBlockExpressions math, int rankCap) {
            typed(y, "when", "tax", "chance");
            double rate = y.contains("tax") ? field(y, "tax", YamlCodec.doubleRange(0, 1)) : 0;
            taxBps = (int) Math.round(rate * 10000);
            when = math.optional(y, "when", "1", R);
            jackpotChance = math.optional(y, "chance", "0", R);
            int maxRank = (jackpotChance.inputs() & R) == 0 ? 0 : rankCap;
            var f = new OneBlockExpressions.Frame(null);
            for (int i = 0; i <= maxRank; i++) {
                f.rank = i;
                jackpotChance.chance(f);
            }
        }
    }

    /** Internal OneBlock class {@code Market}. */
    public static final class Market {
        public final int page, maxPrice, batch;

        public Market(YamlSection y) {
            typed(y, "page", "batch", "cap");
            page = optional(y, "page", 1, 24, 8);
            batch = optional(y, "batch", 1, 128, 64);
            maxPrice = optional(y, "cap", 1, 1000000000, 1000000000);
        }
    }

    /** Internal OneBlock record {@code ChannelTiming}. */
    public record ChannelTiming(int durationMs, int priority) {}

    /** Internal OneBlock class {@code Visual}. */
    public static final class Visual {
        public final int warning, preview;
        public final ChannelTiming progress, event, alert;
        public final YamlFxCodec.Fx fx;

        public Visual(YamlSection display, YamlSection hud, YamlSection alerts, YamlSection forecast) {
            typed(display, "particle", "sound");
            typed(hud, "progress", "event");
            typed(alerts, "warning", "alert");
            typed(forecast, "preview");
            warning = optional(alerts, "warning", 1, 100, 1);
            preview = optional(forecast, "preview", 1, 32, 3);
            progress = timing(hud, "progress", 1500, 20);
            event = timing(hud, "event", 1400, 55);
            alert = timing(alerts, "alert", 1700, 90);
            fx = OneBlockConfig.FX.decodeOrThrow(display);
        }

        private static ChannelTiming timing(YamlSection parent, String key, int defMs, int defPriority) {
            mappings(parent, key);
            if (!parent.contains(key)) return new ChannelTiming(defMs, defPriority);
            var sec = parent.section(key);
            keys(sec, "duration-ms", "priority");
            return new ChannelTiming(
                    optional(sec, "duration-ms", 1, 60000, defMs),
                    optional(sec, "priority", 0, 1000, defPriority)
            );
        }
    }
}
