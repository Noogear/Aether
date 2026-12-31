package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSection;
import com.aether.core.execution.ActionProgram;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Grant;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Price;
import org.bukkit.entity.AbstractSkeleton;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.PiglinBrute;
import org.bukkit.entity.Pillager;
import org.bukkit.entity.Spider;
import org.bukkit.entity.Vindicator;
import org.bukkit.entity.Witch;
import org.bukkit.entity.Zombie;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Unified challenges domain (challenges.kind = realm | dungeon) using when / cost / boost / grants / modifiers. */
public final class OneBlockExpeditions {
    // 波次只接纳可调整生命值、可由遭遇系统直接清理的战斗类型。衍生生物沿用其父类约束。
    static final YamlCodec<EntityType> WAVE_ENEMY = YamlFxCodec.SPAWNABLE_ENTITY.validate(type -> {
        var mob = type.getEntityClass();
        return mob != null && (Zombie.class.isAssignableFrom(mob) || AbstractSkeleton.class.isAssignableFrom(mob)
                || Spider.class.isAssignableFrom(mob) || Vindicator.class.isAssignableFrom(mob)
                || Pillager.class.isAssignableFrom(mob) || PiglinBrute.class.isAssignableFrom(mob)
                || Witch.class.isAssignableFrom(mob));
    }, "waves 不支持的敌人类型");

    /** Internal OneBlock record {@code Wave}. */
    public record Wave(EntityType enemy, int adds, Expr<Frame> hp) {}
    /** Internal OneBlock record {@code Bonus}. */
    public record Bonus(Expr<Frame> when, Price[] cost) {}

    /** Internal OneBlock record {@code Card}. */
    public record Card(
            String id, int slot, Role world, Expr<Frame> when, Price[] price, @Nullable Bonus boost,
            Grant[] rewards, int[] phases, Expr<Frame> blocks, Wave[] waves,
            @Nullable ActionProgram actions
    ) {
        public boolean dungeon() { return waves.length != 0; }

        public boolean enter(OneBlockGame j, Choice c) {
            if (j.get(LEFT) > 0 || j.get(BOSS) > 0 || c.amount() > 1 || c.value() != 0) return false;
            if (c.role() != world || !when.test(j.frame)) return false;
            if (!pay(j, c.amount())) return false;
            return activate(j, c.amount());
        }

        private boolean pay(OneBlockGame j, int amount) {
            j.frame.level = amount;
            if (amount == 0) return OneBlockRewards.pay(j.frame, price);
            if (boost == null || !boost.when.test(j.frame)) return false;
            for (var extra : boost.cost) {
                if (!extra.asset().active()) return false;
                long due = extra.amount().amount(j.frame);
                for (var p : price) if (p.asset() == extra.asset()) due = Math.addExact(due, p.amount().amount(j.frame));
                if (extra.asset().balance(j) < due) return false;
            }
            return OneBlockRewards.pay(j.frame, price) && OneBlockRewards.pay(j.frame, boost.cost);
        }

        private boolean activate(OneBlockGame j, int amount) {
            j.expedition = this;
            j.write(slot, 1);
            if (dungeon()) {
                j.set(BOSS, 1);
                j.set(WAVE, 1);
                j.set(CATALYST, amount);
            } else {
                j.set(REALM, world.ordinal() + 1);
                j.set(STYLE, Math.floorMod(j.entropy(600 + j.get(CLEARS)), phases.length));
                j.set(LEFT, blocks.amount(j.frame));
                j.set(JUICED, amount);
            }
            return true;
        }

        public String quote(OneBlockGame j, int option) {
            j.frame.level = option;
            String base = OneBlockRewards.quote(j.frame, price);
            return option == 0 || boost == null ? base : base + " + " + OneBlockRewards.quote(j.frame, boost.cost);
        }

        public void leave(OneBlockGame j, boolean success) {
            if (success) {
                j.add(CLEARS, 1);
                j.frame.level = j.n(dungeon() ? CATALYST : JUICED);
                OneBlockRewards.grant(j.frame, rewards);
                j.rules.mechanics.fire(dungeon() ? OneBlockRewards.Event.DUNGEON_CLEAR : OneBlockRewards.Event.REALM_CLEAR, j);
                if (actions != null) j.programs.add(actions);
            }
            j.write(slot, 0);
            j.expedition = null;
        }
    }

    public final Map<String, Card> realms = new LinkedHashMap<>();
    public final Map<String, Card> dungeons = new LinkedHashMap<>();
    private final Map<String, Card> all = new LinkedHashMap<>();

    public OneBlockExpeditions(OneBlockContent source, OneBlockExpressions math, OneBlockPack rules) {
        int rankCap = rules.tracks.enabled ? rules.tracks.cap : 0;
        for (var entry : source.all("challenges").entrySet()) {
            String id = entry.getKey();
            var row = entry.getValue();
            boolean dungeon = text(row, "kind").equals("dungeon");
            String key = "challenge." + id;
            var card = compile(id, row, math, rules, math.symbols.slot(key), dungeon, rankCap);
            all.put(key, card);
            if (flag(row, "enabled", true)) (dungeon ? dungeons : realms).put(id, card);
        }
    }

    public @Nullable Card find(Choice c) { return findById(c.id()); }

    public @Nullable Card findById(String id) {
        Card realm = realms.get(id);
        return realm != null ? realm : dungeons.get(id);
    }

    public @Nullable Card byKey(String key) { return all.get(key); }

    public void restore(OneBlockGame j) {
        j.expedition = null;
        if (all.isEmpty() || j.get(BOSS) == 0 && j.get(LEFT) == 0) return;
        for (var card : all.values()) {
            if (j.read(card.slot) == 0) continue;
            if (card.dungeon() != (j.get(BOSS) > 0) || j.get(WAVE) > card.waves.length) break;
            if (card.dungeon() && j.get(WAVE) == 0) break;
            if (!card.dungeon() && j.get(REALM) != card.world.ordinal() + 1) break;
            j.expedition = card;
            return;
        }
        throw new IllegalStateException("在途挑战的 ID 或波次已被删除，请恢复原定义后再结算");
    }

    private static Card compile(
            String id, YamlSection y, OneBlockExpressions math, OneBlockPack rules,
            int slot, boolean dungeon, int rankCap
    ) {
        if (dungeon) named(y, "world", "fallback-world", "when", "cost", "grants", "boost", "waves", "modifiers", "triggers", "actions");
        else named(y, "world", "when", "cost", "grants", "boost", "phases", "blocks", "modifiers", "triggers", "actions");
        Role world = destination(y, rules);
        var phases = "world".equals(y.rawValue("phases")) ? rules.route.pool(world)
                : rules.route.ids(ids(y, "phases").toArray(String[]::new));
        if (!dungeon && phases.length == 0) throw error(y, "phases", "空秘境");
        var waves = waves(y, math, dungeon, rankCap);
        var blocks = math.optional(y, "blocks", "1", R);
        if (!dungeon) validatePositive(y, blocks, 1000000, true, rankCap);
        Bonus boost = compileBoost(y, math);
        return new Card(
                id, slot, world, math.optional(y, "when", "1", GAME),
                OneBlockRewards.prices(math, y, "cost"), boost,
                OneBlockRewards.rewards(math, y, "grants"), phases, blocks, waves,
                OneBlockRewards.actions(y, "actions")
        );
    }

    public static @Nullable Bonus compileBoost(YamlSection y, OneBlockExpressions math) {
        mappings(y, "boost");
        if (!y.contains("boost")) return null;
        var bonus = y.section("boost");
        meta(bonus, "cost", "when");
        var compiled = new Bonus(math.optional(bonus, "when", "1", GAME), OneBlockRewards.prices(math, bonus, "cost"));
        return flag(bonus, "enabled", true) ? compiled : null;
    }

    private static Role destination(YamlSection y, OneBlockPack rules) {
        String key = !rules.on(OneBlockServices.Kind.GATE) && y.contains("fallback-world") ? "fallback-world" : "world";
        return OneBlockTracks.parseRole(y, key);
    }

    private static Wave[] waves(YamlSection y, OneBlockExpressions math, boolean dungeon, int rankCap) {
        var list = OneBlockRewards.list(y, "waves");
        if (dungeon && (list.isEmpty() || list.size() > 32)) throw error(y, "waves", "需要 1 到 32 波");
        var result = new Wave[list.size()];
        for (int i = 0; i < result.length; i++) {
            var row = list.get(i);
            keys(row, "entity", "adds", "hp");
            var enemy = field(row, "entity", WAVE_ENEMY);
            var hp = math.read(row, "hp", R);
            validatePositive(row, hp, 1024, false, rankCap);
            result[i] = new Wave(enemy, number(row, "adds", 0, 4), hp);
        }
        return result;
    }

    private static void validatePositive(YamlSection y, Expr<Frame> expr, int max, boolean integral, int rankCap) {
        var frame = new Frame(null);
        int maxRank = (expr.inputs() & R) == 0 ? 0 : rankCap;
        for (int rank = 0; rank <= maxRank; rank++) {
            frame.rank = rank;
            double amount = integral ? expr.amount(frame) : expr.eval(frame);
            if (amount < 1 || amount > max) throw error(y, "", "挑战参数越界 R" + rank);
        }
    }
}
