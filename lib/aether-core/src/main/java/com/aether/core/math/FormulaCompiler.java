package com.aether.core.math;

import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Package-private recursive-descent parser compiling infix math expressions
 * directly into flat RPN instructions for {@link CompiledFormula}.
 */
final class FormulaCompiler {

    private static final int MAX_PARSE_DEPTH = 64;

    private final String src;
    private final int length;
    private int pos;
    private int parseDepth;

    private final Object2IntLinkedOpenHashMap<String> varTable = new Object2IntLinkedOpenHashMap<>();
    private byte[] opcodes = new byte[16];
    private int[] operands = new int[16];
    private int codeSize;
    private double[] constants = new double[8];
    private int constSize;

    FormulaCompiler(String expression, List<String> fixedVariables) {
        this.src = expression;
        this.length = expression.length();
        this.varTable.defaultReturnValue(-1);
        for (int i = 0, n = fixedVariables.size(); i < n; i++) {
            String name = fixedVariables.get(i);
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Variable name cannot be blank");
            }
            if (!varTable.containsKey(name)) {
                varTable.put(name, varTable.size());
            }
        }
    }

    CompiledFormula compile() {
        skipSpaces();
        if (pos >= length) {
            throw error("Expression cannot be empty");
        }
        parseAdditive();
        skipSpaces();
        if (pos < length) {
            throw error("Unexpected token '" + src.charAt(pos) + "'");
        }
        byte[] finalOps = Arrays.copyOf(opcodes, codeSize);
        return new CompiledFormula(
                src,
                new ArrayList<>(varTable.keySet()),
                finalOps,
                Arrays.copyOf(operands, codeSize),
                Arrays.copyOf(constants, constSize),
                computeMaxStackDepth(finalOps)
        );
    }

    private void parseAdditive() {
        parseMultiplicative();
        while (true) {
            skipSpaces();
            if (match('+')) {
                parseMultiplicative();
                emitBinary(FormulaOps.OP_ADD);
            } else if (match('-')) {
                parseMultiplicative();
                emitBinary(FormulaOps.OP_SUB);
            } else {
                return;
            }
        }
    }

    private void parseMultiplicative() {
        parseUnary();
        while (true) {
            skipSpaces();
            if (match('*')) {
                parseUnary();
                emitBinary(FormulaOps.OP_MUL);
            } else if (match('/')) {
                parseUnary();
                emitBinary(FormulaOps.OP_DIV);
            } else if (match('%')) {
                parseUnary();
                emitBinary(FormulaOps.OP_MOD);
            } else {
                return;
            }
        }
    }

    private void parseUnary() {
        skipSpaces();
        if (match('+')) {
            parseNestedUnary();
            return;
        }
        if (match('-')) {
            parseNestedUnary();
            emitUnary(FormulaOps.OP_NEG);
            return;
        }
        parsePower();
    }

    private void parsePower() {
        parsePrimary();
        skipSpaces();
        if (match('^')) {
            parseNestedUnary();
            emitBinary(FormulaOps.OP_POW);
        }
    }

    private void parseNestedUnary() {
        enterDepth();
        try {
            parseUnary();
        } finally {
            parseDepth--;
        }
    }

    private void parsePrimary() {
        skipSpaces();
        if (pos >= length) throw error("Unexpected end of expression");
        char ch = src.charAt(pos);
        if (ch == '(') {
            pos++;
            enterDepth();
            try {
                parseAdditive();
            } finally {
                parseDepth--;
            }
            skipSpaces();
            if (!match(')')) throw error("Missing closing ')'");
            return;
        }
        if (isDigitOrDot(ch)) {
            parseNumber();
            return;
        }
        if (isIdentStart(ch)) {
            parseIdentifierOrCall();
            return;
        }
        throw error("Unexpected character '" + ch + "'");
    }

    private void parseNumber() {
        int start = pos;
        while (pos < length && isDigitOrDot(src.charAt(pos))) pos++;
        if (pos < length && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
            pos++;
            if (pos < length && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) pos++;
            while (pos < length && Character.isDigit(src.charAt(pos))) pos++;
        }
        String raw = src.substring(start, pos);
        try { emitConst(Double.parseDouble(raw)); }
        catch (NumberFormatException ex) { throw new IllegalArgumentException("Invalid number '" + raw + "' at index " + start, ex); }
    }

    private void parseIdentifierOrCall() {
        int start = pos;
        while (pos < length && isIdentPart(src.charAt(pos))) pos++;
        String ident = src.substring(start, pos);
        skipSpaces();
        if (match('(')) {
            parseFunctionCall(ident, start);
            return;
        }
        Double constant = FormulaOps.lookupConstant(ident.toLowerCase(Locale.ROOT));
        if (constant != null && !varTable.containsKey(ident)) {
            emitConst(constant);
            return;
        }
        int varIndex = varTable.getInt(ident);
        if (varIndex < 0) {
            varIndex = varTable.size();
            varTable.put(ident, varIndex);
        }
        emitRaw(FormulaOps.OP_VAR, varIndex);
    }

    private void parseFunctionCall(String name, int nameStart) {
        FormulaOps.FnSpec spec = FormulaOps.lookupFunction(name.toLowerCase(Locale.ROOT));
        if (spec == null) {
            throw new IllegalArgumentException("Unknown function '" + name + "' at index " + nameStart);
        }
        enterDepth();
        int argCount;
        try {
            argCount = parseCallArgs(name);
        } finally {
            parseDepth--;
        }
        if (argCount != spec.arity()) {
            throw new IllegalArgumentException(
                    "Function '" + name + "' expects " + spec.arity() + " argument(s), got " + argCount
            );
        }
        emitOperator(spec.opcode());
    }

    private int parseCallArgs(String name) {
        int argCount = 0;
        skipSpaces();
        if (match(')')) return 0;
        while (true) {
            parseAdditive();
            argCount++;
            skipSpaces();
            if (match(',')) continue;
            if (match(')')) return argCount;
            throw error("Expected ',' or ')' in call to '" + name + "'");
        }
    }

    private void emitOperator(byte op) {
        if (op < FormulaOps.OP_BINARY_START) emitUnary(op);
        else if (op < FormulaOps.OP_CLAMP) emitBinary(op);
        else emitClamp();
    }

    private void emitUnary(byte op) {
        if (codeSize >= 1 && opcodes[codeSize - 1] == FormulaOps.OP_CONST) {
            int idx = operands[codeSize - 1];
            constants[idx] = FormulaOps.applyUnary(op, constants[idx]);
            return;
        }
        emitRaw(op, 0);
    }

    private void emitBinary(byte op) {
        if (codeSize >= 2 && opcodes[codeSize - 2] == FormulaOps.OP_CONST && opcodes[codeSize - 1] == FormulaOps.OP_CONST) {
            int leftIdx = operands[codeSize - 2];
            double folded = FormulaOps.applyBinary(op, constants[leftIdx], constants[operands[codeSize - 1]]);
            codeSize--;
            constSize = Math.min(constSize, leftIdx + 1);
            constants[leftIdx] = folded;
            return;
        }
        emitRaw(op, 0);
    }

    private void emitClamp() {
        if (codeSize >= 3 && opcodes[codeSize - 3] == FormulaOps.OP_CONST
                && opcodes[codeSize - 2] == FormulaOps.OP_CONST && opcodes[codeSize - 1] == FormulaOps.OP_CONST) {
            int baseIdx = operands[codeSize - 3];
            double folded = FormulaOps.applyClamp(
                    constants[baseIdx], constants[operands[codeSize - 2]], constants[operands[codeSize - 1]]
            );
            codeSize -= 2;
            constSize = Math.min(constSize, baseIdx + 1);
            constants[baseIdx] = folded;
            return;
        }
        emitRaw(FormulaOps.OP_CLAMP, 0);
    }

    private void emitConst(double value) {
        if (constSize == constants.length) {
            constants = Arrays.copyOf(constants, constants.length * 2);
        }
        int idx = constSize++;
        constants[idx] = value;
        emitRaw(FormulaOps.OP_CONST, idx);
    }

    private void emitRaw(byte opcode, int operand) {
        if (codeSize == opcodes.length) {
            opcodes = Arrays.copyOf(opcodes, opcodes.length * 2);
            operands = Arrays.copyOf(operands, operands.length * 2);
        }
        opcodes[codeSize] = opcode;
        operands[codeSize] = operand;
        codeSize++;
    }

    private void enterDepth() {
        if (++parseDepth > MAX_PARSE_DEPTH) {
            throw error("Expression exceeds maximum nesting depth (" + MAX_PARSE_DEPTH + ")");
        }
    }

    private static int computeMaxStackDepth(byte[] ops) {
        int depth = 0, max = 1;
        for (byte op : ops) {
            depth += FormulaOps.stackDelta(op);
            if (depth > max) max = depth;
        }
        return max;
    }

    private void skipSpaces() { while (pos < length && Character.isWhitespace(src.charAt(pos))) pos++; }
    private boolean match(char expected) {
        if (pos < length && src.charAt(pos) == expected) {
            pos++;
            return true;
        }
        return false;
    }
    private IllegalArgumentException error(String detail) { return new IllegalArgumentException(detail + " at index " + pos + " in '" + src + "'"); }
    private static boolean isDigitOrDot(char c) { return (c >= '0' && c <= '9') || c == '.'; }
    private static boolean isIdentStart(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_'; }
    private static boolean isIdentPart(char c) { return isIdentStart(c) || (c >= '0' && c <= '9'); }
}
