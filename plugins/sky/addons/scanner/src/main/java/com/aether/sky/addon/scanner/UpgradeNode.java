package com.aether.sky.addon.scanner;

import com.aether.core.config.YamlSection;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FormulaEngine;
import com.aether.core.registry.TypeRegistry;
import com.aether.sky.api.SkyProblem;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

record UpgradeNode(String id, int base, long step, int limit, int points, CompiledFormula cost, List<String> requires) {
    static TypeRegistry<UpgradeNode> parse(YamlSection config) {
        var tree = new TypeRegistry<UpgradeNode>();
        for (String id : config.keys()) {
            var s = config.section(id);
            var node = new UpgradeNode(id, s.intValue("base", 0), s.longValue("step", 1), s.intValue("limit", 1),
                    s.intValue("points", 1), FormulaEngine.compile(s.string("cost", "0"), "level"), s.stringList("requires"));
            if (node.limit < 1 || node.limit > 1000 || node.base < 0 || node.step <= 0 || node.points < 0) {
                throw new IllegalArgumentException(id);
            }
            long total = Math.addExact(node.base, Math.multiplyExact(node.step, node.limit));
            if (!id.equals("bank_capacity_minor")) Math.toIntExact(total);
            for (int i = 1; i <= node.limit; i++) node.price(i);
            tree.register(id, node);
        }
        var checked = new HashSet<String>();
        for (UpgradeNode node : tree.values()) node.validate(tree, new HashSet<>(), checked);
        return tree;
    }

    private void validate(TypeRegistry<UpgradeNode> tree, Set<String> path, Set<String> checked) {
        if (checked.contains(id)) return;
        if (!path.add(id)) throw new IllegalArgumentException("Cycle: " + id);
        for (String parent : requires) tree.require(parent).validate(tree, path, checked);
        path.remove(id);
        checked.add(id);
    }

    long price(int next) {
        if (next <= 0 || next > limit) throw new SkyProblem("addons.limit");
        double amount = cost.evaluate(next);
        if (!Double.isFinite(amount) || amount < 0 || amount > 9_007_199_254_740_991L) throw new IllegalArgumentException(id);
        return (long) Math.ceil(amount);
    }
}
