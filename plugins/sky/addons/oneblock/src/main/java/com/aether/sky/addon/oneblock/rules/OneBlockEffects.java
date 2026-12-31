package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Locale;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockExpressions.*;

/** Unified passive effect pipeline with single explicit object schema, stat.* channels, and lock-free TagSnapshot. */
public final class OneBlockEffects {
    /** Internal OneBlock enum {@code Channel}. */
    public enum Channel {
        MINING_SPEED, PROGRESS_STEP, YIELD, ACT_YIELD, REBIRTH_SOULS, PITY_STEP,
        CRIT_CHANCE, CRIT_BONUS, COST_MULTIPLIER, GAUGE_DURATION, TAG_WEIGHT
    }

    /** Internal OneBlock enum {@code Operation}. */
    public enum Operation { ADD, RATIO, MULTIPLY, FLOOR, CAP }

    /** Internal OneBlock record {@code Effect}. */
    public record Effect(int channel, Operation op, Expr<Frame> value, @Nullable Expr<Frame> when) {}

    /** Internal OneBlock record {@code Holder}. */
    public record Holder(int slot, @Nullable Role role, Effect[] effects) {
        public void apply(Values out, Frame frame) {
            if (role != null && frame.role != role) return;
            long value = slot == FREE ? 1 : frame.j.effectLevel(slot);
            if (value == 0) return;
            frame.level = (int) value;
            for (Effect effect : effects) {
                if (effect.when == null || effect.when.test(frame)) out.accumulate(effect, frame);
            }
        }
    }

    /** Immutable snapshot published to reader threads for lock-free phase weight lookups. */
    public record TagSnapshot(long version, double[] weights) {
        public static final TagSnapshot EMPTY = new TagSnapshot(0, new double[0]);
    }

    public static final int FREE = Integer.MAX_VALUE;
    public static final int SIZE = Channel.values().length;

    private OneBlockEffects() {}

    public static Effect[] compileList(OneBlockExpressions math, YamlSection owner, String key, OneBlockWeights.Tags tags) {
        YamlNode raw = owner.asNode().entries().get(key);
        if (raw == null) return new Effect[0];
        if (!(raw instanceof YamlNode.Seq seq) || seq.size() > 128) throw error(owner, key, "需要效果对象列表，最多 128 项");
        var out = new Effect[seq.size()];
        for (int i = 0; i < seq.size(); i++) out[i] = compileNode(math, seq.elements().get(i), tags);
        return out;
    }

    private static Effect compileNode(OneBlockExpressions math, YamlNode node, OneBlockWeights.Tags tags) {
        if (!(node instanceof YamlNode.Mapping map)) {
            throw error(node, "效果项必须为标准对象 {channel, op, value, target?, when?}");
        }
        YamlSection y = map.section();
        keys(y, "channel", "op", "value", "target", "when");
        Channel channel = parseChannel(text(y, "channel"), y);
        String target = y.contains("target") ? text(y, "target") : null;
        int index = resolveIndex(math, channel, target, y, tags);
        Operation op = parseOperation(text(y, "op"), y);
        Expr<Frame> value = math.read(y, "value", HOLDER);
        Expr<Frame> when = y.contains("when") ? math.read(y, "when", HOLDER) : null;
        if (value.inputs() == 0) check(op, value.eval(new Frame(null)), node);
        return new Effect(index, op, value, when);
    }

    private static Channel parseChannel(String raw, YamlSection y) {
        if (!raw.startsWith("stat.")) throw error(y, "channel", "效果通道须使用 stat.<name> 小写格式: " + raw);
        String suffix = raw.substring(5);
        for (Channel c : Channel.values()) {
            if (c.name().toLowerCase(Locale.ROOT).equals(suffix)) return c;
        }
        throw error(y, "channel", "未知效果通道 " + raw);
    }

    private static Operation parseOperation(String raw, YamlSection y) {
        for (Operation op : Operation.values()) {
            if (op.name().toLowerCase(Locale.ROOT).equals(raw)) return op;
        }
        throw error(y, "op", "op 仅支持小写 add、ratio、multiply、floor、cap: " + raw);
    }

    private static int resolveIndex(
            OneBlockExpressions math, Channel channel, @Nullable String target, YamlSection y, OneBlockWeights.Tags tags
    ) {
        return switch (channel) {
            case TAG_WEIGHT -> {
                if (target == null) throw error(y, "target", "stat.tag_weight 必须指定 target 标签");
                yield SIZE + tags.register("tag." + target);
            }
            case COST_MULTIPLIER -> resolveStateTarget(math, target, "per-block", "cost.", y, tags);
            case GAUGE_DURATION -> resolveStateTarget(math, target, "gauge", "gauge.", y, tags);
            default -> {
                if (target != null) throw error(y, "target", channel + " 不支持 target 字段");
                yield channel.ordinal();
            }
        };
    }

    private static int resolveStateTarget(
            OneBlockExpressions math, @Nullable String target, String expectedKind,
            String prefix, YamlSection y, OneBlockWeights.Tags tags
    ) {
        if (target == null) throw error(y, "target", "必须指定目标状态 ID");
        if (!math.symbols.isStateKind(target, expectedKind)) {
            throw error(y, "target", "目标状态必须是 kind=" + expectedKind + ": " + target);
        }
        return SIZE + tags.register(prefix + target);
    }

    private static void check(Operation op, double value, YamlNode node) {
        if (op != Operation.ADD && op != Operation.RATIO && value < 0) throw error(node, "倍率和界限不能为负");
    }

    /** Internal OneBlock class {@code Values}. */
    public static final class Values {
        private final double[] add;
        private final double[] pct;
        private final double[] scale;
        private final double[] floor;
        private final double[] cap;
        private final int tagCount;
        public boolean dirty = true;
        private @Nullable Role cachedRole;
        public long version;
        public volatile TagSnapshot tagSnapshot = TagSnapshot.EMPTY;

        public Values(int tags, boolean publishTags) {
            tagCount = publishTags ? tags : 0;
            add = new double[SIZE + tags];
            pct = new double[add.length];
            scale = new double[add.length];
            floor = new double[add.length];
            cap = new double[add.length];
        }

        public void refresh(Frame frame, Holder[] holders, Role role) {
            if (!dirty && cachedRole == role) return;
            int previous = frame.level;
            Role prevRole = frame.role;
            frame.role = role;
            Arrays.fill(add, 0);
            Arrays.fill(pct, 1);
            Arrays.fill(scale, 1);
            Arrays.fill(floor, 0);
            Arrays.fill(cap, 1_000_000);
            for (Holder holder : holders) holder.apply(this, frame);
            for (int i = 0; i < add.length; i++) scale[i] *= pct[i];
            frame.level = previous;
            frame.role = prevRole;
            dirty = false;
            cachedRole = role;
            version++;
            publishTagSnapshot();
        }

        private void publishTagSnapshot() {
            if (tagCount == 0) {
                tagSnapshot = TagSnapshot.EMPTY;
                return;
            }
            TagSnapshot prev = tagSnapshot;
            double[] old = prev.weights();
            if (old.length == tagCount) {
                boolean same = true;
                for (int i = 0; i < tagCount; i++) {
                    if (Double.doubleToLongBits(old[i]) != Double.doubleToLongBits(result(SIZE + i, 1))) {
                        same = false;
                        break;
                    }
                }
                if (same) return;
            } else if (old.length == 0 && allUnitTagWeights()) {
                return;
            }
            double[] weights = new double[tagCount];
            for (int i = 0; i < tagCount; i++) weights[i] = result(SIZE + i, 1);
            tagSnapshot = new TagSnapshot(version, weights);
        }

        private boolean allUnitTagWeights() {
            for (int i = 0; i < tagCount; i++) if (result(SIZE + i, 1) != 1.0) return false;
            return true;
        }

        private void accumulate(Effect e, Frame frame) {
            double v = e.value.eval(frame);
            int i = e.channel;
            switch (e.op) {
                case ADD -> add[i] += v;
                case RATIO -> pct[i] += v;
                case MULTIPLY -> scale[i] *= v;
                case FLOOR -> floor[i] = Math.max(floor[i], v);
                case CAP -> cap[i] = Math.min(cap[i], v);
            }
        }

        public double value(Channel key, double base) { return result(key.ordinal(), base); }
        public double target(Channel key, int index, double base) { return result(SIZE + index, value(key, base)); }
        public double weight(int index) { return result(SIZE + index, 1); }

        private double result(int i, double base) {
            double value = (base + add[i]) * scale[i];
            if (!Double.isFinite(value)) throw new IllegalStateException("Non-finite OneBlock effect");
            return Math.max(floor[i], Math.min(cap[i], value));
        }
    }
}
