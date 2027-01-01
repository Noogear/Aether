package com.aether.shop.domain;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 诊断树中明确区分实际缺失与达到遍历深度或环路的截断节点。 */
public final class AtomEligibilityValidator {
    private AtomEligibilityValidator() {}

    /** 由目录或配方快照产生的追踪结果。 */
    public record Result(Set<String> missing, Set<String> truncated) {}

    public static Result inspect(String target, Map<String, List<String>> dependencies, Set<String> known, int depth) {
        if (depth < 0) throw new IllegalArgumentException("Negative depth");
        var result = new Result(new HashSet<>(), new HashSet<>());
        visit(target, dependencies, known, depth, new HashSet<>(), result);
        return new Result(Set.copyOf(result.missing), Set.copyOf(result.truncated));
    }

    private static void visit(String key, Map<String, List<String>> dependencies, Set<String> known,
                              int depth, Set<String> path, Result result) {
        if (known.contains(key)) return;
        if (depth == 0 || !path.add(key)) {
            result.truncated.add(key);
            return;
        }
        var children = dependencies.get(key);
        if (children == null || children.isEmpty()) result.missing.add(key);
        else for (var next : children) visit(next, dependencies, known, depth - 1, path, result);
        path.remove(key);
    }
}
