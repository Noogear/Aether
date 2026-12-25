package com.aether.core.db;

import org.jspecify.annotations.Nullable;

import java.sql.ResultSet;
import java.sql.SQLException;

/** Row reader facade wrapping a {@link ResultSet} without exposing {@code java.sql.*}. */
public final class SqlRow {

    private final ResultSet rs;

    SqlRow(ResultSet rs) {
        this.rs = rs;
    }

    public String getString(int index) {
        try {
            String value = rs.getString(index);
            if (value == null) {
                throw new IllegalStateException("Unexpected SQL NULL at column " + index + " (use nullableString)");
            }
            return value;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public @Nullable String nullableString(int index) {
        try {
            return rs.getString(index);
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public int getInt(int index) {
        try {
            return rs.getInt(index);
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public long getLong(int index) {
        try {
            return rs.getLong(index);
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public double getDouble(int index) {
        try {
            return rs.getDouble(index);
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public boolean getBoolean(int index) {
        try {
            return rs.getBoolean(index);
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public @Nullable Integer nullableInt(int index) {
        try {
            int val = rs.getInt(index);
            return rs.wasNull() ? null : val;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public @Nullable Long nullableLong(int index) {
        try {
            long val = rs.getLong(index);
            return rs.wasNull() ? null : val;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public @Nullable Double nullableDouble(int index) {
        try {
            double val = rs.getDouble(index);
            return rs.wasNull() ? null : val;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public @Nullable Boolean nullableBoolean(int index) {
        try {
            boolean val = rs.getBoolean(index);
            return rs.wasNull() ? null : val;
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }

    public byte @Nullable [] getBytes(int index) {
        try {
            return rs.getBytes(index);
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        }
    }
}
