package com.aether.core.db;

import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Explicit-SQL session facade exposing typed queries, updates, and batches
 * without leaking {@code java.sql.*} types onto callers (enforcing {@code SINK-02} across business plugins).
 */
public final class SqlSession {

    /** Functional callback binding positional parameters onto a prepared SQL statement. */
    @FunctionalInterface
    public interface ParamBinder {
        ParamBinder NONE = ignored -> {};

        void bind(SqlParams params);
    }

    /** Functional callback binding each batch item onto a prepared SQL statement. */
    @FunctionalInterface
    public interface BatchBinder<T> {
        void bind(SqlParams params, T item);
    }

    /** Functional callback mapping a current {@link SqlRow} into a typed value. */
    @FunctionalInterface
    public interface RowMapper<T> {
        T map(SqlRow row);
    }

    /** Functional unit of SQL work returning a typed result within a session or transaction. */
    @FunctionalInterface
    public interface SqlWork<T> {
        T execute(SqlSession session);
    }

    /** Functional unit of SQL work returning no value within a session or transaction. */
    @FunctionalInterface
    public interface SqlVoidWork {
        void execute(SqlSession session);
    }

    private final Connection connection;

    SqlSession(Connection connection) {
        this.connection = Objects.requireNonNull(connection, "connection");
    }

    public void execute(String sql) {
        try (Statement st = connection.createStatement()) {
            st.execute(sql);
        } catch (SQLException ex) {
            throw new UncheckedSqlException("DDL/SQL execution failed", ex);
        }
    }

    public int update(String sql, ParamBinder binder) {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            binder.bind(new SqlParams(ps));
            return ps.executeUpdate();
        } catch (SQLException ex) {
            throw new UncheckedSqlException("SQL update failed", ex);
        }
    }

    public <T> int[] batch(String sql, List<T> items, BatchBinder<T> binder) {
        if (items.isEmpty()) {
            return new int[0];
        }
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            SqlParams params = new SqlParams(ps);
            for (int i = 0, n = items.size(); i < n; i++) {
                binder.bind(params, items.get(i));
                ps.addBatch();
            }
            return ps.executeBatch();
        } catch (SQLException ex) {
            throw new UncheckedSqlException("SQL batch failed", ex);
        }
    }

    public <T> @Nullable T queryOne(String sql, ParamBinder binder, RowMapper<T> mapper) {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            binder.bind(new SqlParams(ps));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapper.map(new SqlRow(rs)) : null;
            }
        } catch (SQLException ex) {
            throw new UncheckedSqlException("SQL queryOne failed", ex);
        }
    }

    /** Streams rows without retaining the mapper's result or the borrowed row wrapper. */
    public void forEachRow(String sql, ParamBinder binder, java.util.function.Consumer<SqlRow> reader) {
        try (var ps = connection.prepareStatement(sql)) {
            binder.bind(new SqlParams(ps));
            ps.setFetchSize(256);
            try (var rows = ps.executeQuery()) {
                var row = new SqlRow(rows);
                while (rows.next()) reader.accept(row);
            }
        } catch (SQLException ex) {
            throw new UncheckedSqlException("SQL row iteration failed", ex);
        }
    }

    /** Exports tables in the supplied parent-first order. The caller owns the stream. */
    public void exportTables(List<String> tables, java.io.OutputStream output) {
        TableArchive.write(connection, List.copyOf(tables), output);
    }

    /** Replaces a matching schema inside a write transaction using caller-supplied table names only. */
    public void restoreTables(List<String> tables, java.io.InputStream input) {
        TableArchive.restore(connection, List.copyOf(tables), input);
    }

    public <T> List<T> queryList(String sql, ParamBinder binder, RowMapper<T> mapper) {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            binder.bind(new SqlParams(ps));
            try (ResultSet rs = ps.executeQuery()) {
                List<T> rows = new ArrayList<>();
                SqlRow row = new SqlRow(rs);
                while (rs.next()) {
                    rows.add(mapper.map(row));
                }
                return rows;
            }
        } catch (SQLException ex) {
            throw new UncheckedSqlException("SQL queryList failed", ex);
        }
    }
}
