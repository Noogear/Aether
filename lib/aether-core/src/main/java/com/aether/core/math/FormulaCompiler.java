package com.aether.core.math;

import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Package-private zero-regex recursive-descent parser compiling infix math expressions
 * directly into flat RPN instructions for {@link CompiledFormula}.
 */
final class FormulaCompiler {

    private final String src;
    private final int length;
    private int pos;

    private final Object2IntLinkedOpenHashMap<String> varTable = new Object2IntLinkedOpenHashMap<>();
    private byte[] opcodes = new byte[16];
    private int[] operands = new int[16];
    private int codeSize;
    private double[] constants = new double[8];
    private int constSize;
    private int stackDepth;
    private int maxStackDepth;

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
        return new CompiledFormula(
                src,
                new ArrayList<>(varTable.keySet()),
                Arrays.copyOf(opcodes, codeSize),
                Arrays.copyOf(operands, codeSize),
                Arrays.copyOf(constants, constSize),
                maxStackDepth
        );
    }

    private void parseAdditive() {
        parseMultiplicative();
        while (true) {
            skipSpaces();
            if (match('+')) {
                parseMultiplicative();
                emitBinary(FormulaOps.BinaryOp.ADD);
            } else if (match('-')) {
                parseMultiplicative();
                emitBinary(FormulaOps.BinaryOp.SUB);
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
                emitBinary(FormulaOps.BinaryOp.MUL);
            } else if (match('/')) {
                parseUnary();
                emitBinary(FormulaOps.BinaryOp.DIV);
            } else if (match('%')) {
                parseUnary();
                emitBinary(FormulaOps.BinaryOp.MOD);
            } else {
                return;
            }
        }
    }

    private void parseUnary() {
        skipSpaces();
        if (match('+')) {
            parseUnary();
            return;
        }
        if (match('-')) {
            parseUnary();
            emit(FormulaOps.OP_UNARY, FormulaOps.UnaryOp.NEG.ordinal(), 0);
            return;
        }
        parsePower();
    }

    private void parsePower() {
        parsePrimary();
        skipSpaces();
        if (match('^')) {
            parseUnary();
            emitBinary(FormulaOps.BinaryOp.POW);
        }
    }

    private void parsePrimary() {
        skipSpaces();
        if (pos >= length) {
            throw error("Unexpected end of expression");
        }
        char ch = src.charAt(pos);
        if (ch == '(') {
            pos++;
            parseAdditive();
            skipSpaces();
            if (!match(')')) {
                throw error("Missing closing ')'");
            }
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
        while (pos < length && isDigitOrDot(src.charAt(pos))) {
            pos++;
        }
        if (pos < length && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
            pos++;
            if (pos < length && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
                pos++;
            }
            while (pos < length && Character.isDigit(src.charAt(pos))) {
                pos++;
            }
        }
        String raw = src.substring(start, pos);
        try {
            emitConst(Double.parseDouble(raw));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid number '" + raw + "' at index " + start, ex);
        }
    }

    private void parseIdentifierOrCall() {
        int start = pos;
        while (pos < length && isIdentPart(src.charAt(pos))) {
            pos++;
        }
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
        emit(FormulaOps.OP_VAR, varIndex, +1);
    }

    private void parseFunctionCall(String name, int nameStart) {
        FormulaOps.FnSpec spec = FormulaOps.lookupFunction(name.toLowerCase(Locale.ROOT));
        if (spec == null) {
            throw new IllegalArgumentException("Unknown function '" + name + "' at index " + nameStart);
        }
        int argCount = 0;
        skipSpaces();
        if (!match(')')) {
            while (true) {
                parseAdditive();
                argCount++;
                skipSpaces();
                if (match(',')) {
                    continue;
                }
                if (match(')')) {
                    break;
                }
                throw error("Expected ',' or ')' in call to '" + name + "'");
            }
        }
        if (argCount != spec.arity()) {
            throw new IllegalArgumentException(
                    "Function '" + name + "' expects " + spec.arity() + " argument(s), got " + argCount
            );
        }
        emit(spec.opcode(), spec.opOrdinal(), 1 - argCount);
    }

    private void emitConst(double value) {
        if (constSize == constants.length) {
            constants = Arrays.copyOf(constants, constants.length * 2);
        }
        int idx = constSize++;
        constants[idx] = value;
        emit(FormulaOps.OP_CONST, idx, +1);
    }

    private void emitBinary(FormulaOps.BinaryOp op) {
        emit(FormulaOps.OP_BINARY, op.ordinal(), -1);
    }

    private void emit(byte opcode, int operand, int stackDelta) {
        if (codeSize == opcodes.length) {
            opcodes = Arrays.copyOf(opcodes, opcodes.length * 2);
            operands = Arrays.copyOf(operands, operands.length * 2);
        }
        opcodes[codeSize] = opcode;
        operands[codeSize] = operand;
        codeSize++;
        stackDepth += stackDelta;
        if (stackDepth > maxStackDepth) {
            maxStackDepth = stackDepth;
        }
    }

    private void skipSpaces() {
        while (pos < length && Character.isWhitespace(src.charAt(pos))) {
            pos++;
        }
    }

    private boolean match(char expected) {
        if (pos < length && src.charAt(pos) == expected) {
            pos++;
            return true;
        }
        return false;
    }

    private IllegalArgumentException error(String detail) {
        return new IllegalArgumentException(detail + " at index " + pos + " in '" + src + "'");
    }

    private static boolean isDigitOrDot(char c) {
        return (c >= '0' && c <= '9') || c == '.';
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }
}
