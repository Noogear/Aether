package com.aether.core.db;

import org.jspecify.annotations.Nullable;

import java.sql.SQLException;

/** Unchecked SQL exception insulating callers from raw {@code java.sql.SQLException} public API leakage. */
public final class UncheckedSqlException extends RuntimeException {

    private final @Nullable String sqlState;
    private final int errorCode;

    UncheckedSqlException(String message, SQLException cause) {
        super(message, cause);
        this.sqlState = cause.getSQLState();
        this.errorCode = cause.getErrorCode();
    }

    UncheckedSqlException(SQLException cause) {
        super(cause.getMessage(), cause);
        this.sqlState = cause.getSQLState();
        this.errorCode = cause.getErrorCode();
    }

    public @Nullable String sqlState() {
        return sqlState;
    }

    public int errorCode() {
        return errorCode;
    }
}
