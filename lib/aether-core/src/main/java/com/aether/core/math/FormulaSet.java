package com.aether.core.math;

import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Compiles deterministic rules over named constants, tables and other rules. Resolvers bind
 * external variables once, including the input mask and state slots used for invalidation.
 */
public final class FormulaSet<S> {
    private static final int MAX_DEPTH = 16;

    /** A named expression, its diagnostic location and the inputs visible at that location. */
    public record Definition(String expression, String path, int allowed) {}

    /** A scoped primitive reader and the state slots it depends on. */
    public record Variable<S>(int mask, BoundFormula.DoubleInput<S> read, int... slots) {
        public Variable {
            if (mask == 0) throw new IllegalArgumentException("Dynamic inputs require a scope bit");
            Objects.requireNonNull(read, "read");
        }
    }

    /** Immutable compiled expression. Slot metadata is read during assembly, never during evaluation. */
    public static final class Expr<S> {
        private final BoundFormula<S> function;
        private final int inputs;
        private final int[] slots;
        private final String path;
        private final int depth;

        private Expr(BoundFormula<S> function, int inputs, int[] slots, String path, int depth) {
            this.function = function;
            this.inputs = inputs;
            this.slots = slots;
            this.path = path;
            this.depth = depth;
        }

        public int inputs() { return inputs; }
        public int[] slots() { return slots.clone(); }

        public double eval(S scope) {
            double value = function.eval(scope);
            if (!Double.isFinite(value)) throw new IllegalArgumentException(path + " 结果不是有限数");
            return value;
        }

        public boolean test(S scope) { return eval(scope) != 0; }

        public long amount(S scope) {
            double value = eval(scope);
            if (value < 0 || value > 9007199254740991L || value != Math.rint(value)) {
                throw new IllegalArgumentException(path + " 要求非负整数，请显式 round 或 floor");
            }
            return (long) value;
        }

        public double chance(S scope) {
            double value = eval(scope);
            if (value < 0 || value > 1) throw new IllegalArgumentException(path + " 概率越界");
            return value;
        }
    }

    private final Object2DoubleOpenHashMap<String> constants;
    private final Map<String, double[]> tables = new HashMap<>();
    private final Map<String, Definition> definitions;
    private final Map<String, Expr<S>> compiled = new HashMap<>();
    private final Set<String> resolving = new HashSet<>();
    private final Function<String, Variable<S>> resolver;

    public FormulaSet(Map<String, Double> constants, Map<String, double[]> tables, Map<String, Definition> definitions,
                      Function<String, Variable<S>> resolver) {
        this.constants = new Object2DoubleOpenHashMap<>(constants);
        this.definitions = Map.copyOf(definitions);
        this.resolver = resolver;
        constants.forEach((id, value) -> {
            if (!Double.isFinite(value)) throw new IllegalArgumentException("Invalid constant " + id);
        });
        tables.forEach((id, values) -> {
            if (values.length == 0 || constants.containsKey(id)) throw new IllegalArgumentException("Invalid table " + id);
            for (double value : values) if (!Double.isFinite(value)) throw new IllegalArgumentException("Invalid table " + id);
            this.tables.put(id, values.clone());
        });
        for (String name : definitions.keySet()) {
            if (constants.containsKey(name) || tables.containsKey(name)) throw new IllegalArgumentException("Duplicate formula " + name);
            named(name);
        }
    }

    private Expr<S> named(String name) {
        var old = compiled.get(name);
        if (old != null) return old;
        if (resolving.size() >= MAX_DEPTH || !resolving.add(name)) {
            throw new IllegalArgumentException("公式循环或超过 16 层 " + name);
        }
        Definition definition = definitions.get(name);
        try {
            Expr<S> result = compile(definition.path, definition.expression, definition.allowed);
            if (result.depth >= MAX_DEPTH) throw new IllegalArgumentException("公式超过 16 层 " + name);
            if (result.function.isConstant()) constants.put(name, result.function.constantValue());
            compiled.put(name, result);
            return result;
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(definition.path + " " + invalid.getMessage(), invalid);
        } finally {
            resolving.remove(name);
        }
    }

    public Expr<S> compile(String path, String expression, int allowed) {
        if (expression.isBlank() || expression.length() > 2048) throw new IllegalArgumentException("空白或过长的公式");
        var binding = new Binding(path, allowed);
        return binding.compile(FormulaParser.parseRule(expression, binding::lookup), expression);
    }

    private final class Binding {
        private final String path;
        private final int allowed;
        private final Map<String, Variable<S>> lookups = new HashMap<>();
        private int depth;

        Binding(String path, int allowed) {
            this.path = path;
            this.allowed = allowed;
        }

        FormulaNode lookup(String table, FormulaNode index) {
            double[] data = tables.get(table);
            if (data == null) throw new IllegalArgumentException("未知查表 " + table);
            Expr<S> idx = compile(index, path + "#lookup");
            if (idx.function.isConstant()) return new FormulaNode.Lit(at(data, idx.function.constantValue()));
            String id = "$" + lookups.size();
            lookups.put(id, new Variable<>(idx.inputs, scope -> at(data, idx.eval(scope)), idx.slots));
            return new FormulaNode.Var(id);
        }

        private static double at(double[] data, double index) {
            return data[Math.clamp((int) index, 0, data.length - 1)];
        }

        Expr<S> compile(FormulaNode parsed, String expression) {
            for (String name : FormulaNode.collectVarNames(parsed)) {
                if (definitions.containsKey(name)) depth = Math.max(depth, 1 + named(name).depth);
            }
            var formula = FormulaEngine.bindRule(expression, parsed, constants);
            var names = formula.variableNames();
            if (names.isEmpty()) {
                var constant = BoundFormula.<S>constant(formula.evaluateConstant());
                return new Expr<>(constant, 0, new int[0], path, depth);
            }
            @SuppressWarnings("unchecked")
            var readers = (BoundFormula.DoubleInput<S>[]) new BoundFormula.DoubleInput<?>[names.size()];
            var slots = new IntLinkedOpenHashSet();
            int mask = 0;
            for (int i = 0; i < names.size(); i++) {
                var variable = resolve(names.get(i));
                readers[i] = variable.read;
                mask |= variable.mask;
                for (int slot : variable.slots) slots.add(slot);
            }
            if ((mask & ~allowed) != 0) throw new IllegalArgumentException("当前作用域不可引用 " + names);
            return new Expr<>(BoundFormula.of(formula, readers), mask, slots.toIntArray(), path, depth);
        }

        private Variable<S> resolve(String id) {
            var local = lookups.get(id);
            if (local != null) return local;
            var sub = compiled.get(id);
            if (sub != null) return new Variable<>(sub.inputs, sub::eval, sub.slots);
            return resolver.apply(id);
        }
    }
}
