package com.aether.shop.domain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 排除配置中的矿石标签，按能够独立补全的配方数与影响范围排序。 */
public final class MissingAtomAdvisor {
    private MissingAtomAdvisor() {}

    /** distinct 表示受影响的目标数。 */
    public record Advice(String key, int unlocks, int distinct) {
        long score() { return 5L * unlocks + distinct; }
    }

    public static List<Advice> rank(Map<String, List<String>> dependencies, Set<String> known, Set<String> excluded, int depth) {
        var counts = new HashMap<String, Advice>();
        for (String product : dependencies.keySet()) {
            var result = AtomEligibilityValidator.inspect(product, dependencies, known, depth);
            int unlock = result.truncated().isEmpty() && result.missing().size() == 1 ? 1 : 0;
            for (String key : result.missing()) {
                if (excluded.contains(key)) continue;
                counts.compute(key, (k, old) -> old == null ? new Advice(k, unlock, 1)
                        : new Advice(k, old.unlocks + unlock, old.distinct + 1));
            }
        }
        var advice = new ArrayList<>(counts.values());
        advice.sort(Comparator.comparingLong(Advice::score).reversed().thenComparing(Advice::key));
        return List.copyOf(advice);
    }
}
