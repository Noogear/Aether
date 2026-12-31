package com.aether.sky.addon.oneblock.rules;

import com.aether.core.execution.ConditionExpr;
import com.aether.core.math.SeedMath;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockEffects.TagSnapshot;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Predicate;

/** Lock-free, thread-safe dynamic phase entry weights driven by native stage entry tags and TagSnapshot. */
public final class OneBlockWeights {
    /** Internal OneBlock class {@code Tags}. */
    public static final class Tags {
        private final Object2IntOpenHashMap<String> indices = new Object2IntOpenHashMap<>();

        public int register(String id) {
            if (!indices.containsKey(id)) indices.put(id, indices.size());
            return indices.getInt(id);
        }

        public int lookup(String id) { return indices.getOrDefault(id, -1); }
        public int size() { return indices.size(); }
    }

    private final Map<PhaseConfig, int[][]> phaseTags = new IdentityHashMap<>();

    public OneBlockWeights(OneBlockPack rules, Tags tags) {
        if (tags.size() == 0) return;
        for (var phase : rules.phases.phases()) {
            int[][] map = indexPhase(phase, tags);
            if (map != null) phaseTags.put(phase, map);
        }
    }

    public boolean hasTags() { return !phaseTags.isEmpty(); }

    private static int @Nullable [][] indexPhase(PhaseConfig phase, Tags tags) {
        int n = phase.entryCount();
        int[][] result = null;
        for (int i = 0; i < n; i++) {
            var entryTags = phase.entryAt(i).tags();
            if (entryTags.isEmpty()) continue;
            int[] matched = matchTags(entryTags, tags);
            if (matched.length == 0) continue;
            if (result == null) result = new int[n][];
            result[i] = matched;
        }
        return result;
    }

    private static int[] matchTags(java.util.List<String> entryTags, Tags tags) {
        int count = 0;
        for (String tag : entryTags) if (tags.lookup("tag." + tag) >= 0) count++;
        if (count == 0) return new int[0];
        int[] out = new int[count];
        int pos = 0;
        for (String tag : entryTags) {
            int idx = tags.lookup("tag." + tag);
            if (idx >= 0) out[pos++] = idx;
        }
        return out;
    }

    /** Thread-safe reader window backed solely by immutable volatile CdfCache + TagSnapshot. */
    public static final class Window {
        private record CdfCache(PhaseConfig phase, long version, boolean changed, double[] cdf) {}
        private volatile @Nullable CdfCache cache;

        public int pick(OneBlockGame j, PhaseConfig phase, long seed, Predicate<@Nullable ConditionExpr> condTest) {
            int[][] entryTags = j.rules.weights.phaseTags.get(phase);
            if (entryTags == null) return -1;
            TagSnapshot snap = j.tagSnapshot();
            if (snap.weights().length == 0) return -1;
            if (phase.hasConditionalEntries()) return pickConditional(phase, entryTags, snap.weights(), seed, condTest);
            CdfCache current = cache;
            if (current == null || current.phase != phase || current.version != snap.version()) {
                current = rebuild(phase, entryTags, snap);
                cache = current;
            }
            if (!current.changed) return -1;
            double[] cdf = current.cdf;
            double sum = cdf[cdf.length - 1];
            if (sum <= 0 || !Double.isFinite(sum)) return -1;
            return searchCdf(cdf, SeedMath.unit(seed) * sum);
        }

        private static CdfCache rebuild(PhaseConfig phase, int[][] entryTags, TagSnapshot snap) {
            double[] tagWeights = snap.weights();
            double[] cdf = new double[entryTags.length];
            double total = 0;
            boolean changed = false;
            for (int i = 0; i < entryTags.length; i++) {
                double mult = multiplier(entryTags[i], tagWeights);
                changed |= mult != 1;
                total += phase.weightAt(i) * Math.max(0, mult);
                cdf[i] = total;
            }
            return new CdfCache(phase, snap.version(), changed, cdf);
        }

        public static int pickConditional(
                PhaseConfig phase, int @Nullable [][] tags, double @Nullable [] weights,
                long seed, Predicate<@Nullable ConditionExpr> test
        ) {
            int n = phase.entryCount();
            boolean[] large = n <= Long.SIZE ? null : new boolean[n];
            long bits = 0;
            double base = 0;
            double total = 0;
            for (int i = 0; i < n; i++) {
                if (!test.test(phase.entryAt(i).condition())) continue;
                if (large == null) bits |= 1L << i;
                else large[i] = true;
                base += phase.weightAt(i);
                total += weight(phase, tags, weights, i);
            }
            if (base <= 0) throw new IllegalStateException("No eligible phase fallback " + phase.id());
            if (!usable(total)) {
                tags = null;
                total = base;
            }
            double ticket = SeedMath.unit(seed) * total;
            int fallback = 0;
            for (int i = 0; i < n; i++) {
                if (large == null ? (bits & (1L << i)) == 0 : !large[i]) continue;
                double part = weight(phase, tags, weights, i);
                if (part <= 0) continue;
                fallback = i;
                ticket -= part;
                if (ticket < 0) return i;
            }
            return fallback;
        }

        private static boolean usable(double total) { return total > 0 && Double.isFinite(total); }

        private static double weight(PhaseConfig phase, int @Nullable [][] tags, double @Nullable [] weights, int i) {
            if (tags == null || weights == null) return phase.weightAt(i);
            return phase.weightAt(i) * Math.max(0, multiplier(tags[i], weights));
        }

        private static double multiplier(int @Nullable [] tags, double[] tagWeights) {
            if (tags == null) return 1;
            double mult = 1;
            for (int idx : tags) if (idx < tagWeights.length) mult *= tagWeights[idx];
            return mult;
        }

        private static int searchCdf(double[] cdf, double target) {
            int low = 0;
            int high = cdf.length - 1;
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (target < cdf[mid]) high = mid;
                else low = mid + 1;
            }
            return low;
        }
    }
}
