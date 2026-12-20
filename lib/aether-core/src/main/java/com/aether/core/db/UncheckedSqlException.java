package com.aether.core.db;

import java.sql.SQLException;

/** Unchecked SQL exception insulating business plugins from raw {@code java.sql.SQLException} imports. */
public final class UncheckedSqlException extends RuntimeException {

    public UncheckedSqlException(String message, SQLException cause) {
        super(message, cause);
    }

    public UncheckedSqlException(SQLException cause) {
        super(cause.getMessage(), cause);
    }
}
