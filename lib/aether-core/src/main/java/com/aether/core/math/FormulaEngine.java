package com.aether.core.math;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * Compiled mathematical and boolean expression engine with algebraic pre-baking, dead-branch
 * pruning, cost-ordered short-circuit chains, hardware {@link Math#fma} affine specialization,
 * and cached JDK 25 bytecode compilation.
 */
public final class FormulaEngine {

    private static final int COMPILE_CACHE_LIMIT = 4_096;

    private record CompileKey(boolean safeMath, String expression, List<String> fixedVars) {}

    private static final Cache<CompileKey, CompiledFormula> COMPILE_CACHE = Caffeine.newBuilder()
            .maximumSize(COMPILE_CACHE_LIMIT)
            .build();

    private FormulaEngine() {}

    /** Compiles an expression in IEEE-754 mode, discovering variables in encounter order. */
    public static CompiledFormula compile(String expression) {
        return compileFrozen(Objects.requireNonNull(expression, "expression"), List.of(), false);
    }

    /** Compiles an expression with a fixed leading variable order. */
    public static CompiledFormula compile(String expression, List<String> fixedVariableOrder) {
        return compileUntrusted(expression, fixedVariableOrder, false);
    }

    /** Compiles an expression with a fixed leading variable order. */
    public static CompiledFormula compile(String expression, String... fixedVariableOrder) {
        return compileFrozen(
                Objects.requireNonNull(expression, "expression"),
                List.of(Objects.requireNonNull(fixedVariableOrder, "fixedVariableOrder")),
                false
        );
    }

    /**
     * Compiles an expression in NaN-safe mode where division/modulo by near-zero
     * ({@code |b| < 1e-12}) and {@code sqrt(x)} for {@code x <= 0} yield {@code 0.0}.
     */
    public static CompiledFormula compileSafe(String expression) {
        return compileFrozen(Objects.requireNonNull(expression, "expression"), List.of(), true);
    }

    /** Compiles a NaN-safe expression with a fixed leading variable order. */
    public static CompiledFormula compileSafe(String expression, List<String> fixedVariableOrder) {
        return compileUntrusted(expression, fixedVariableOrder, true);
    }

    /** Compiles a NaN-safe expression with a fixed leading variable order. */
    public static CompiledFormula compileSafe(String expression, String... fixedVariableOrder) {
        return compileFrozen(
                Objects.requireNonNull(expression, "expression"),
                List.of(Objects.requireNonNull(fixedVariableOrder, "fixedVariableOrder")),
                true
        );
    }

    /** One-shot evaluation for constant expressions in IEEE-754 mode. */
    public static double evaluate(String expression) {
        return compile(expression).evaluateConstant();
    }

    /** One-shot evaluation for constant expressions in NaN-safe mode. */
    public static double evaluateSafe(String expression) {
        return compileSafe(expression).evaluateConstant();
    }

    /**
     * Attempts to fold {@code expression} completely into a constant given {@code constants}
     * without generating any bytecode classes.
     */
    public static OptionalDouble tryFoldConstant(String expression, Map<String, Double> constants, boolean safeMath) {
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(constants, "constants");
        FormulaNode parsed = FormulaParser.parse(expression, null);
        FormulaNode canonical = FormulaSimplifier.canonicalize(parsed, constants, safeMath);
        return canonical instanceof FormulaNode.Lit(double v) ? OptionalDouble.of(v) : OptionalDouble.empty();
    }

    /**
     * Partially evaluates and algebraically pre-bakes {@code expression} against {@code constants},
     * compiling the folded AST over {@code dynamicVariableOrder}.
     */
    public static CompiledFormula bindConstants(
            String expression,
            Map<String, Double> constants,
            boolean safeMath,
            String... dynamicVariableOrder
    ) {
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(constants, "constants");
        Objects.requireNonNull(dynamicVariableOrder, "dynamicVariableOrder");
        return bindConstantsTrusted(expression, constants, safeMath, List.of(dynamicVariableOrder));
    }

    static CompiledFormula bindConstantsTrusted(
            String expression,
            Map<String, Double> constants,
            boolean safeMath,
            List<String> dynamicVariableOrder
    ) {
        Object2IntLinkedOpenHashMap<String> indexMap = buildFixedTable(dynamicVariableOrder);
        FormulaNode parsed = FormulaParser.parse(expression, indexMap);
        FormulaNode canonical = FormulaSimplifier.canonicalize(parsed, constants, safeMath);
        return buildCompiled(expression, canonical, indexMap, safeMath, true);
    }

    static CompiledFormula bindRule(String expression, FormulaNode parsed, Map<String, Double> constants) {
        FormulaNode canonical = FormulaSimplifier.canonicalize(parsed, constants, false);
        return buildCompiled(expression, canonical, buildFixedTable(List.of()), false, true);
    }

    /** YAML codec decoding a numeric scalar or formula string in IEEE-754 mode. */
    public static YamlCodec<CompiledFormula> codec() {
        return codec(List.of(), false);
    }

    /** YAML codec decoding a formula with fixed leading variable order in IEEE-754 mode. */
    public static YamlCodec<CompiledFormula> codec(List<String> fixedVariableOrder) {
        return codec(fixedVariableOrder, false);
    }

    /** YAML codec decoding a numeric scalar or formula string in NaN-safe mode. */
    public static YamlCodec<CompiledFormula> safeCodec() {
        return codec(List.of(), true);
    }

    /** YAML codec decoding a NaN-safe formula with fixed leading variable order. */
    public static YamlCodec<CompiledFormula> safeCodec(List<String> fixedVariableOrder) {
        return codec(fixedVariableOrder, true);
    }

    private static YamlCodec<CompiledFormula> codec(List<String> fixedVars, boolean safeMath) {
        List<String> frozenVars = List.copyOf(Objects.requireNonNull(fixedVars, "fixedVariableOrder"));
        return (node, diag) -> {
            if (!(node instanceof YamlNode.Scalar scalar)) {
                diag.error(node.span(), node.path(), "Expected formula string or number");
                return null;
            }
            String raw = scalar.asString();
            try {
                return compileFrozen(raw, frozenVars, safeMath);
            } catch (IllegalArgumentException ex) {
                diag.error(node.span(), node.path(), "Invalid formula: " + ex.getMessage());
                return null;
            }
        };
    }

    /** Returns the approximate number of cached {@link CompiledFormula} entries. */
    public static int cacheSize() {
        COMPILE_CACHE.cleanUp();
        return Math.toIntExact(COMPILE_CACHE.estimatedSize());
    }

    /** Returns the approximate number of cached compiled bytecode shape factories. */
    public static int shapeCacheSize() {
        return FormulaBytecodeCompiler.shapeCacheSize();
    }

    /** Evicts all cached compiled formulas and bytecode shape factories. */
    public static void clearCache() {
        COMPILE_CACHE.invalidateAll();
        FormulaBytecodeCompiler.clearCache();
    }

    private static CompiledFormula compileUntrusted(String expression, List<String> fixedVars, boolean safeMath) {
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(fixedVars, "fixedVariableOrder");
        return compileFrozen(expression, List.copyOf(fixedVars), safeMath);
    }

    private static CompiledFormula compileFrozen(String expression, List<String> frozenVars, boolean safeMath) {
        CompileKey key = new CompileKey(safeMath, expression, frozenVars);
        return COMPILE_CACHE.get(key, k -> doCompile(k.expression(), k.fixedVars(), k.safeMath()));
    }

    private static CompiledFormula doCompile(String expression, List<String> fixedVars, boolean safeMath) {
        Object2IntLinkedOpenHashMap<String> indexMap = buildFixedTable(fixedVars);
        FormulaNode parsed = FormulaParser.parse(expression, indexMap);
        for (String name : FormulaNode.collectVarNames(parsed)) {
            if (!indexMap.containsKey(name)) {
                indexMap.put(name, indexMap.size());
            }
        }
        FormulaNode canonical = FormulaSimplifier.canonicalize(parsed, safeMath);
        return buildCompiled(expression, canonical, indexMap, safeMath, false);
    }

    private static CompiledFormula buildCompiled(
            String expression,
            FormulaNode canonical,
            Object2IntLinkedOpenHashMap<String> indexMap,
            boolean safeMath,
            boolean discoverMissing
    ) {
        List<String> rawRefs = FormulaNode.collectVarNames(canonical);
        List<String> referenced = rawRefs.isEmpty() ? List.of() : List.copyOf(new LinkedHashSet<>(rawRefs));
        if (discoverMissing) {
            for (int i = 0, n = referenced.size(); i < n; i++) {
                String name = referenced.get(i);
                if (!indexMap.containsKey(name)) {
                    indexMap.put(name, indexMap.size());
                }
            }
        }
        FormulaNode bound = FormulaNode.bindIndices(canonical, indexMap);
        FormulaKernel kernel = FormulaBytecodeCompiler.compileKernel(bound, safeMath);
        return new CompiledFormula(
                expression,
                safeMath,
                List.copyOf(indexMap.keySet()),
                referenced,
                FormulaNode.hasBranch(bound),
                kernel
        );
    }

    private static Object2IntLinkedOpenHashMap<String> buildFixedTable(List<String> fixedVars) {
        Object2IntLinkedOpenHashMap<String> table = new Object2IntLinkedOpenHashMap<>(Math.max(4, fixedVars.size() * 2));
        table.defaultReturnValue(-1);
        for (int i = 0, n = fixedVars.size(); i < n; i++) {
            String name = fixedVars.get(i);
            if (name.isBlank()) {
                throw new IllegalArgumentException("Variable name cannot be blank");
            }
            if (!table.containsKey(name)) {
                table.put(name, table.size());
            }
        }
        return table;
    }
}
