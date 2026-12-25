package com.aether.engine.ui.view.core;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlLoader;
import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionParser;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ExecutionContext;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FormulaEngine;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.CompiledPlaceholderTemplate;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.internal.ViewExecutionContext;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ViewConditionMathAndShortestPathTest {

    @Test
    void evaluatesArithmeticComparisonsMathPredicatesAndStaticFolding() {
        AtomicInteger balCalls = new AtomicInteger();
        CompiledNamespace ns = CompiledNamespace.builder("eco")
                .exact("bal", p -> {
                    balCalls.incrementAndGet();
                    return "1500";
                })
                .exact("level", p -> "20")
                .build();

        try (PlaceholderService placeholders = new PlaceholderService()) {
            placeholders.registerNamespace(ns);
            Player alice = stubPlayer("Alice");
            TextParams params = TextParams.ofMap(Map.of(
                    "entry.level", "12",
                    "var.a", "4",
                    "var.b", "6",
                    "var.x", "7",
                    "var.flag", "1",
                    "var.kebab", "fire-fox",
                    "var.bad", "not_a_number"
            ));
            ExecutionContext ctx = ExecutionContext.create()
                    .withFallbackParams(params::string)
                    .withPlaceholders(ViewExecutionContext.placeholderResolver(placeholders, alice))
                    .withPermissions(Set.of("pets.use")::contains);

            // Compile-time static folding collapses pure constant expressions directly to ALWAYS_TRUE / ALWAYS_FALSE
            assertSame(ConditionExpr.ALWAYS_TRUE, ConditionExpr.parse("10 > 5 && 2 + 3 == 5"));
            assertSame(ConditionExpr.ALWAYS_FALSE, ConditionExpr.parse("false && %eco_bal% >= 100"));
            assertSame(ConditionExpr.ALWAYS_TRUE, ConditionExpr.parse("true || %eco_bal% >= 99999"));
            assertSame(ConditionExpr.ALWAYS_FALSE, ConditionExpr.parse("!true"));
            assertSame(ConditionExpr.ALWAYS_TRUE, ConditionExpr.parse("'fire_fox' starts_with 'fire'"));
            assertEquals(0, balCalls.get());

            // Arithmetic comparisons, parenthesized math groups, modulo with PAPI, and math(...) calls
            assertTrue(ConditionExpr.parse("{entry.level} * 100 <= %eco_bal%").test(ctx));
            assertTrue(ConditionExpr.parse("({var.a} + {var.b}) * 2 == 20").test(ctx));
            assertTrue(ConditionExpr.parse("clamp({var.x}, 0, 10) >= 5").test(ctx));
            assertTrue(ConditionExpr.parse("%eco_level% % 10 == 0").test(ctx));
            assertTrue(ConditionExpr.parse("math({var.a} > 0 && {var.b} * 2 >= 12)").test(ctx));
            assertTrue(ConditionExpr.parse("{var.kebab} == fire-fox").test(ctx));
            assertFalse(ConditionExpr.parse("{var.bad} + 1 > 0").test(ctx));

            // Lazy short-circuit inside math(...): untaken ternary branch must never call %eco_bal%
            int beforeLazy = balCalls.get();
            assertTrue(ConditionExpr.parse("math({var.flag} ? {var.b} : %eco_bal%) >= 5").test(ctx));
            assertEquals(beforeLazy, balCalls.get());

            // Invalid math syntax reports diagnostic cleanly
            ConfigDiagnostics diag = new ConfigDiagnostics();
            assertNull(ConditionExpr.parse("math(1 + )", SourceSpan.ofSource("t"), "cond", diag));
            assertTrue(diag.hasErrors());
        }
    }

    @Test
    void automaticallyReordersPureChainsToShortestPathCostOrder() {
        AtomicInteger papiCalls = new AtomicInteger();
        AtomicInteger permCalls = new AtomicInteger();
        CompiledNamespace ns = CompiledNamespace.builder("vault")
                .exact("bal", p -> {
                    papiCalls.incrementAndGet();
                    return "2000";
                })
                .build();

        try (PlaceholderService placeholders = new PlaceholderService()) {
            placeholders.registerNamespace(ns);
            Player alice = stubPlayer("Alice");

            // Author wrote expensive PAPI first, permission second, local memory param last
            ConditionExpr andCond = ConditionExpr.parse("%vault_bal% >= 1000 && perm(pets.use) && {pet.owned} == true");

            // Case 1: local param false -> BOTH perm and PAPI skipped!
            ExecutionContext ctx1 = ExecutionContext.create()
                    .withFallbackParams(Map.of("pet.owned", "false")::get)
                    .withPlaceholders(ViewExecutionContext.placeholderResolver(placeholders, alice))
                    .withPermissions(node -> {
                        permCalls.incrementAndGet();
                        return true;
                    });
            assertFalse(andCond.test(ctx1));
            assertEquals(0, permCalls.get(), "Permission check should be short-circuited by cheaper local param");
            assertEquals(0, papiCalls.get(), "PAPI check should be short-circuited by cheaper local param");

            // Case 2: local param true, perm false -> PAPI still skipped!
            ExecutionContext ctx2 = ExecutionContext.create()
                    .withFallbackParams(Map.of("pet.owned", "true")::get)
                    .withPlaceholders(ViewExecutionContext.placeholderResolver(placeholders, alice))
                    .withPermissions(node -> {
                        permCalls.incrementAndGet();
                        return false;
                    });
            assertFalse(andCond.test(ctx2));
            assertEquals(1, permCalls.get());
            assertEquals(0, papiCalls.get(), "PAPI check should be short-circuited by cheaper perm check");

            // Case 3: both local param and perm pass -> PAPI finally evaluated
            ExecutionContext ctx3 = ExecutionContext.create()
                    .withFallbackParams(Map.of("pet.owned", "true")::get)
                    .withPlaceholders(ViewExecutionContext.placeholderResolver(placeholders, alice))
                    .withPermissions(node -> {
                        permCalls.incrementAndGet();
                        return true;
                    });
            assertTrue(andCond.test(ctx3));
            assertEquals(2, permCalls.get());
            assertEquals(1, papiCalls.get());

            // Disjunction || also puts cheaper local param ahead of expensive PAPI
            ConditionExpr orCond = ConditionExpr.parse("%vault_bal% >= 99999 || {pet.owned} == true");
            assertTrue(orCond.test(ctx3));
            assertEquals(1, papiCalls.get(), "OR should short-circuit on cheaper local param before invoking PAPI");

            // Placeholder FormulaBinding lazy evaluation skips untaken PAPI branch
            CompiledPlaceholderTemplate.FormulaBinding binding = CompiledPlaceholderTemplate.compileForFormula(
                    "%vault_bal% > 0 ? 1 : %vault_bal% * 2"
            );
            CompiledFormula formula = FormulaEngine.compile(binding.rewrittenExpression(), binding.variableNames());
            assertEquals(1.0D, binding.evaluateFormula(formula, placeholders, alice, alice), 1e-9D);
            assertEquals(2, papiCalls.get());

            // Declarative set: key math(...) compiles into SetVar.mathExpr and formats integer results cleanly
            ConfigDiagnostics actDiag = new ConfigDiagnostics();
            ActionNode act = ActionParser.core().nodeCodec().decode(
                    YamlLoader.parseString("a: \"set: total math({var.qty} * 25 + 10)\"").asNode().entries().get("a"),
                    actDiag
            );
            assertFalse(actDiag.hasErrors(), actDiag::formatReport);
            ActionNode.SetVar setVar = (ActionNode.SetVar) act;
            assertEquals("total", setVar.key());
            ExecutionContext mathCtx = ExecutionContext.create().withFallbackParams(Map.of("var.qty", "4")::get);
            assertEquals("110", setVar.mathExpr().formatValue(mathCtx));
        }
    }

    private static Player stubPlayer(String name) {
        UUID uid = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> name;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }
}
