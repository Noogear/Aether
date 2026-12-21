package com.aether.core.config;

import java.util.Objects;

/**
 * Immutable 1-based source location ({@code source:line:column}) extracted from SnakeYAML 2.2 AST marks.
 * Line/column values {@code <= 0} indicate a document-level or synthetic location.
 */
public record SourceSpan(String source, int line, int column) {

    public static final SourceSpan UNKNOWN = new SourceSpan("<unknown>", 0, 0);

    public SourceSpan {
        Objects.requireNonNull(source, "source");
        if (source.isBlank()) {
            source = "<unknown>";
        }
        line = Math.max(0, line);
        column = Math.max(0, column);
    }

    public static SourceSpan ofSource(String source) {
        return new SourceSpan(source, 0, 0);
    }

    public boolean hasLine() {
        return line > 0;
    }

    public String format() {
        if (line <= 0) {
            return source;
        }
        return column > 0 ? source + ":" + line + ":" + column : source + ":" + line;
    }

    @Override
    public String toString() {
        return format();
    }
}
