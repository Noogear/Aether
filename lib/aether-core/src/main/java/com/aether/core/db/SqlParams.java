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

    public SqlParams setBoolean(int index, boolean value) {
        try {
            statement.setBoolean(index, value);
            return this;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public SqlParams setNullableInt(int index, @Nullable Integer value) {
        try {
            if (value == null) statement.setNull(index, Types.INTEGER);
            else statement.setInt(index, value);
            return this;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public SqlParams setNullableLong(int index, @Nullable Long value) {
        try {
            if (value == null) statement.setNull(index, Types.BIGINT);
            else statement.setLong(index, value);
            return this;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public SqlParams setNullableDouble(int index, @Nullable Double value) {
        try {
            if (value == null) statement.setNull(index, Types.DOUBLE);
            else statement.setDouble(index, value);
            return this;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public SqlParams setNullableBoolean(int index, @Nullable Boolean value) {
        try {
            if (value == null) statement.setNull(index, Types.BOOLEAN);
            else statement.setBoolean(index, value);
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
