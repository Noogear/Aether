package com.aether.core.db;

import org.jspecify.annotations.Nullable;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;

/** Parameter binder facade wrapping a {@link PreparedStatement} without exposing {@code java.sql.*}. */
public final class SqlParams {

    private final PreparedStatement statement;

    SqlParams(PreparedStatement statement) {
        this.statement = statement;
    }

    public SqlParams setString(int index, @Nullable String value) {
        try {
            if (value == null) statement.setNull(index, Types.VARCHAR);
            else statement.setString(index, value);
            return this;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public SqlParams setInt(int index, int value) {
        try {
            statement.setInt(index, value);
            return this;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public SqlParams setLong(int index, long value) {
        try {
            statement.setLong(index, value);
            return this;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public SqlParams setDouble(int index, double value) {
        try {
            statement.setDouble(index, value);
            return this;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public SqlParams setBytes(int index, byte @Nullable [] value) {
        try {
            if (value == null) statement.setNull(index, Types.BLOB);
            else statement.setBytes(index, value);
            return this;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }
}
