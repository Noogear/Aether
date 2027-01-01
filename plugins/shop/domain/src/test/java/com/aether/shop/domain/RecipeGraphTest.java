package com.aether.shop.domain;

import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ExecutionContext;
import com.aether.shop.domain.RecipeGraphEngine.*;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class RecipeGraphTest {
    @Test void truncatedPathsAreNotMissingRootsAndMineralsArePolicyData() {
        var graph = Map.of("root", List.of("branch", "missing", "raw"), "branch", List.of("cycle", "far"),
                "cycle", List.of("branch"), "far", List.of("deeper"));
        var report = AtomEligibilityValidator.inspect("root", graph, Set.of(), 3);
        assertEquals(Set.of("branch", "deeper"), report.truncated());
        assertEquals(Set.of("missing", "raw"), report.missing());
        var ranked = MissingAtomAdvisor.rank(graph, Set.of("far"), Set.of("raw"), 5);
        assertEquals(List.of(new MissingAtomAdvisor.Advice("missing", 0, 1)), ranked);
    }

    @Test void compressionCyclesHaveToBalanceAndReachAnIndependentPricedSource() {
        var gate = ConditionExpr.ALWAYS_TRUE;
        var compress = new Recipe("pack", List.of(new Choice(List.of("unit"), 9)), 1, gate, true, List.of());
        var unpack = new Recipe("unpack", List.of(new Choice(List.of("block"), 1)), 9, gate, true, List.of());
        var source = new Recipe("source", List.of(new Choice(List.of("ore"), 1)), 1, gate, true, List.of());
        var block = new Node(gate, List.of(compress));
        var nodes = new java.util.LinkedHashMap<String, Node>();
        nodes.put("unit", new Node(gate, List.of(unpack, source)));
        nodes.put("block", block);
        nodes.put("ore", new Node(gate, List.of()));
        var plans = RecipeGraphEngine.compile(nodes, 8);
        assertEquals(9, plans.get("block").getFirst().ingredients().getFirst().units(1));
        assertEquals(plans, RecipeGraphEngine.compile(nodes.reversed(), 8));
        var bad = new Recipe("bad", unpack.slots(), 10, gate, true, List.of());
        nodes.put("unit", new Node(gate, List.of(source, bad)));
        assertThrows(IllegalArgumentException.class, () -> RecipeGraphEngine.compile(nodes, 8));
        nodes.put("unit", new Node(gate, List.of(unpack)));
        assertThrows(IllegalArgumentException.class, () -> RecipeGraphEngine.compile(nodes, 8));
    }

    @Test void branchGatesAreBoundToTheExactPlanAndSurviveNestedExpansion() {
        var a = new Node(ConditionExpr.parse("perm(a)"), List.of());
        var b = new Node(ConditionExpr.parse("perm(b)"), List.of());
        var choice = new Choice(List.of("a", "b"), 1);
        var link = new Recipe("branch", List.of(choice), 1, ConditionExpr.ALWAYS_TRUE, true, List.of());
        var nested = new Recipe("combine", List.of(new Choice(List.of("c"), 1)), 2, ConditionExpr.ALWAYS_TRUE, true,
                List.of(new Adjustment(new Ingredient("tool", 1, 8), true)));
        var nodes = Map.of("a", a, "b", b, "c", new Node(ConditionExpr.ALWAYS_TRUE, List.of(link)),
                "d", new Node(ConditionExpr.ALWAYS_TRUE, List.of(nested)), "tool", new Node(ConditionExpr.ALWAYS_TRUE, List.of()));
        var plans = RecipeGraphEngine.compile(nodes, 4).get("d");
        assertEquals(2, plans.size());
        for (var identity : List.of(Set.<String>of(), Set.of("a"), Set.of("b"), Set.of("a", "b"))) {
            var ctx = ExecutionContext.create().withPermissions(identity::contains);
            for (var plan : plans) {
                assertEquals(identity.contains(plan.ingredients().getFirst().key()), plan.allows(ctx, true, 2));
                assertFalse(plan.allows(ctx, true, 1));
                assertEquals(16, plan.adjustments().getFirst().item().denominator());
            }
        }
        assertThrows(IllegalArgumentException.class, () -> RecipeGraphEngine.compile(nodes, 1));
    }
}
