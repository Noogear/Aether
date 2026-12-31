package com.aether.core.math;

import com.aether.core.math.FormulaSet.Definition;
import com.aether.core.math.FormulaSet.Variable;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class FormulaSetTest {
    private static final class Scope extends BoundFormula.Frame {
        int level;
    }

    private static FormulaSet<Scope> rules(Map<String, Definition> definitions) {
        return new FormulaSet<>(Map.of("a.base", 2d), Map.of("a.prices", new double[]{2, 4, 9}), definitions,
                name -> switch (name) {
                    case "ctx.level" -> new Variable<>(1, s -> s.level, 3);
                    case "ctx.fail" -> new Variable<>(2, s -> { throw new IllegalStateException(); }, 7);
                    default -> throw new IllegalArgumentException(name);
                });
    }

    @Test
    void nestedLookupsCarryScopesAndSlotsAndRestoreLazyReaders() {
        var set = rules(Map.of("b.price", new Definition("lookup(a.prices, max(-1, ctx.level))", "price", 1)));
        var expr = set.compile("cost", "ctx.level == 1 ? ctx.fail : b.price + a.base", 3);
        assertEquals(3, expr.inputs());
        assertArrayEquals(new int[]{3, 7}, expr.slots());
        assertThrows(IllegalArgumentException.class, () -> set.compile("cost", "b.price", 2));
        var scope = new Scope();
        scope.level = -3;
        assertEquals(4, expr.amount(scope));
        scope.level = 1;
        assertThrows(IllegalStateException.class, () -> expr.eval(scope));
        assertThrows(IllegalStateException.class, () -> scope.applyAsDouble(0));
        scope.level = 999;
        assertEquals(11, expr.amount(scope));
        assertEquals(9, set.compile("cost", "lookup(a.prices, lookup(a.prices, ctx.level))", 1).amount(scope));
        assertEquals(9, set.compile("cost", "lookup(a.prices, a.base)", 0).amount(scope));
    }

    @Test
    void rejectsCyclesEvenWithPreviouslyCompiledDependenciesAndChecksResultDomains() {
        var defs = new LinkedHashMap<String, Definition>();
        for (int i = 0; i < 16; i++) {
            defs.put("a.f" + i, new Definition(i == 0 ? "a.base" : "a.f" + (i - 1), "f" + i, 3));
        }
        var set = rules(defs);
        defs.put("a.f16", new Definition("a.f15", "too deep", 3));
        assertThrows(IllegalArgumentException.class, () -> rules(defs));
        assertThrows(IllegalArgumentException.class, () -> rules(Map.of("a.x", new Definition("a.x", "x", 3))));
        for (var bad : List.of("rand()", "RaNd(0, 2)", "{ctx.level}", "lookup(a.prices)", "lookup(a.none, 2)", "1/0")) {
            assertThrows(IllegalArgumentException.class, () -> set.compile("bad", bad, 3), bad);
        }
        var scope = new Scope();
        assertThrows(IllegalArgumentException.class, () -> set.compile("value", "1.5", 0).amount(scope));
        assertThrows(IllegalArgumentException.class, () -> set.compile("value", "2", 0).chance(scope));
        assertTrue(set.compile("value", "1", 0).test(scope));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("ctx.level"));
    }
}
