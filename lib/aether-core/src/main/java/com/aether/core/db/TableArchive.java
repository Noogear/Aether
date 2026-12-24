package com.aether.core.db;

import org.jspecify.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

final class TableArchive {
    private static final int HEADER = 0x41544232;
    private static final int FIELD_LIMIT = 64 * 1024 * 1024;
    private static final int BATCH_SIZE = 500;

    private TableArchive() {}

    private static void validate(List<String> tables) {
        if (new HashSet<>(tables).size() != tables.size() || tables.isEmpty()) throw new IllegalArgumentException("Table order");
        for (String name : tables) {
            if (!name.matches("[a-zA-Z_][a-zA-Z0-9_]*")) throw new IllegalArgumentException("Invalid table identifier");
        }
    }

    static void write(Connection connection, List<String> tables, OutputStream destination) {
        validate(tables);
        var out = new DataOutputStream(new BufferedOutputStream(destination, 65_536));
        try {
            out.writeInt(HEADER);
            out.writeInt(tables.size());
            for (String table : tables) {
                out.writeUTF(table);
                export(connection, table, out);
            }
            out.writeInt(HEADER);
            out.flush();
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void export(Connection conn, String name, DataOutputStream out) throws SQLException, IOException {
        try (var query = conn.prepareStatement("SELECT * FROM " + name)) {
            query.setFetchSize(128);
            try (var rs = query.executeQuery()) {
                var meta = rs.getMetaData();
                int count = meta.getColumnCount();
                out.writeInt(count);
                for (int i = 1; i <= count; i++) out.writeUTF(meta.getColumnName(i));
                while (rs.next()) {
                    out.writeByte(1);
                    for (int i = 1; i <= count; i++) writeCell(out, rs.getObject(i));
                }
                out.writeByte(0);
            }
        }
    }

    private static void writeCell(DataOutputStream out, @org.jspecify.annotations.Nullable Object value) throws IOException {
        switch (value) {
            case null -> out.writeByte(0);
            case byte[] bytes -> bytes(out, 1, bytes);
            case String text -> bytes(out, 2, text.getBytes(StandardCharsets.UTF_8));
            case Byte n -> integer(out, n);
            case Short n -> integer(out, n);
            case Integer n -> integer(out, n);
            case Long n -> integer(out, n);
            case Float n -> real(out, n.doubleValue());
            case Double n -> real(out, n);
            case Boolean b -> bool(out, b);
            case BigDecimal d -> bytes(out, 6, d.toPlainString().getBytes(StandardCharsets.UTF_8));
            case Timestamp t -> timestamp(out, t.getTime());
            default -> throw new IOException("Unsupported column type: " + value.getClass().getName());
        }
    }

    private static void integer(DataOutputStream out, long n) throws IOException {
        out.writeByte(3);
        out.writeLong(n);
    }

    private static void real(DataOutputStream out, double n) throws IOException {
        out.writeByte(4);
        out.writeDouble(n);
    }

    private static void bool(DataOutputStream out, boolean value) throws IOException {
        out.writeByte(5);
        out.writeBoolean(value);
    }

    private static void timestamp(DataOutputStream out, long millis) throws IOException {
        out.writeByte(7);
        out.writeLong(millis);
    }

    private static void bytes(DataOutputStream out, int tag, byte[] bytes) throws IOException {
        if (bytes.length > FIELD_LIMIT) throw new IOException("Oversized value");
        out.writeByte(tag);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static void restore(Connection connection, List<String> tables, InputStream source) {
        validate(tables);
        var in = new DataInputStream(new BufferedInputStream(source, 65_536));
        try {
            if (connection.getAutoCommit()) throw new IllegalStateException("Restore requires a write transaction");
            if (in.readInt() != HEADER || in.readInt() != tables.size()) throw new IOException("Invalid archive header");
            try (var statement = connection.createStatement()) {
                for (String table : tables.reversed()) statement.executeUpdate("DELETE FROM " + table);
            }
            for (String table : tables) {
                if (!in.readUTF().equals(table)) throw new IOException("Unexpected table, expected " + table);
                insert(connection, table, in);
            }
            if (in.readInt() != HEADER || in.read() != -1) throw new IOException("Invalid archive footer");
            resetSequences(connection, tables);
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private record ColumnMeta(List<String> names, int[] sqlTypes) {}

    private static void insert(Connection conn, String table, DataInputStream in) throws IOException, SQLException {
        ColumnMeta meta = readAndVerifyColumns(conn, table, in);
        String colList = String.join(",", meta.names);
        String params = String.join(",", Collections.nCopies(meta.names.size(), "?"));
        try (var ps = conn.prepareStatement("INSERT INTO " + table + " (" + colList + ") VALUES (" + params + ")")) {
            int marker;
            int pending = 0;
            while ((marker = in.readUnsignedByte()) == 1) {
                for (int i = 1; i <= meta.names.size(); i++) readCell(in, ps, i, meta.sqlTypes[i - 1]);
                ps.addBatch();
                if (++pending >= BATCH_SIZE) {
                    ps.executeBatch();
                    pending = 0;
                }
            }
            if (marker != 0) throw new IOException("Invalid row marker");
            if (pending > 0) ps.executeBatch();
        }
    }

    private static ColumnMeta readAndVerifyColumns(Connection conn, String table, DataInputStream in) throws IOException, SQLException {
        try (var ps = conn.prepareStatement("SELECT * FROM " + table + " WHERE 1=0"); var rows = ps.executeQuery()) {
            ResultSetMetaData meta = rows.getMetaData();
            int count = meta.getColumnCount();
            if (in.readInt() != count) throw new IOException("Column count mismatch for " + table);
            List<String> names = new ArrayList<>(count);
            int[] sqlTypes = new int[count];
            for (int i = 1; i <= count; i++) {
                String archiveCol = in.readUTF().toLowerCase(Locale.ROOT);
                String actualCol = meta.getColumnName(i).toLowerCase(Locale.ROOT);
                if (!archiveCol.equals(actualCol)) throw new IOException("Column mismatch in " + table + ": " + archiveCol + " vs " + actualCol);
                names.add(meta.getColumnName(i));
                sqlTypes[i - 1] = meta.getColumnType(i);
            }
            return new ColumnMeta(names, sqlTypes);
        }
    }

    private static void readCell(DataInputStream in, PreparedStatement ps, int index, int sqlType) throws SQLException, IOException {
        switch (in.readUnsignedByte()) {
            case 0 -> ps.setNull(index, sqlType);
            case 1 -> ps.setBytes(index, readBytes(in));
            case 2 -> ps.setString(index, new String(readBytes(in), StandardCharsets.UTF_8));
            case 3 -> ps.setLong(index, in.readLong());
            case 4 -> ps.setDouble(index, in.readDouble());
            case 5 -> ps.setBoolean(index, in.readBoolean());
            case 6 -> ps.setBigDecimal(index, new BigDecimal(new String(readBytes(in), StandardCharsets.UTF_8)));
            case 7 -> ps.setTimestamp(index, new Timestamp(in.readLong()));
            default -> throw new IOException("Invalid value tag");
        }
    }

    private static void resetSequences(Connection conn, List<String> tables) throws SQLException {
        String product = conn.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
        if (product.contains("sqlite")) resetSqliteSequences(conn, tables);
        else if (product.contains("postgres")) resetPostgresSequences(conn, tables);
    }

    private static void resetSqliteSequences(Connection conn, List<String> tables) throws SQLException {
        try (var check = conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sqlite_sequence'");
             var exists = check.executeQuery()) {
            if (!exists.next()) return;
        }
        for (String table : tables) {
            if (!hasSqliteAutoincrement(conn, table)) continue;
            String pk = singleIntegerPk(conn, table);
            if (pk == null || !pk.matches("[a-zA-Z_][a-zA-Z0-9_]*")) continue;
            long max = queryMaxId(conn, table, pk);
            try (var del = conn.prepareStatement("DELETE FROM sqlite_sequence WHERE name=?")) {
                del.setString(1, table);
                del.executeUpdate();
            }
            if (max > 0L) {
                try (var ins = conn.prepareStatement("INSERT INTO sqlite_sequence(name, seq) VALUES (?, ?)")) {
                    ins.setString(1, table);
                    ins.setLong(2, max);
                    ins.executeUpdate();
                }
            }
        }
    }

    private static boolean hasSqliteAutoincrement(Connection conn, String table) throws SQLException {
        try (var ps = conn.prepareStatement("SELECT sql FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (var rs = ps.executeQuery()) {
                return rs.next() && rs.getString(1) != null
                        && rs.getString(1).toLowerCase(Locale.ROOT).contains("autoincrement");
            }
        }
    }

    private static @Nullable String singleIntegerPk(Connection conn, String table) throws SQLException {
        String pk = null;
        int pkCount = 0;
        try (var info = conn.prepareStatement("PRAGMA table_info(" + table + ")"); var rs = info.executeQuery()) {
            while (rs.next()) {
                if (rs.getInt("pk") > 0) {
                    pkCount++;
                    if (rs.getInt("pk") == 1 && "integer".equalsIgnoreCase(rs.getString("type"))) {
                        pk = rs.getString("name");
                    }
                }
            }
        }
        return pkCount == 1 ? pk : null;
    }

    private static void resetPostgresSequences(Connection conn, List<String> tables) throws SQLException {
        for (String table : tables) {
            try (var ps = conn.prepareStatement(
                    "SELECT column_name, pg_get_serial_sequence(?, column_name) FROM information_schema.columns "
                            + "WHERE table_schema = current_schema() AND table_name = ?")) {
                String lower = table.toLowerCase(Locale.ROOT);
                ps.setString(1, lower);
                ps.setString(2, lower);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String col = rs.getString(1);
                        String seq = rs.getString(2);
                        if (seq == null || col == null || !col.matches("[a-zA-Z_][a-zA-Z0-9_]*")) continue;
                        long max = queryMaxId(conn, table, col);
                        try (var set = conn.prepareStatement("SELECT setval(CAST(? AS regclass), ?, ?)");
                             var ignored = bindAndQuerySetval(set, seq, Math.max(1L, max), max > 0L)) {
                            // ResultSet closed by try-with-resources
                        }
                    }
                }
            }
        }
    }

    private static java.sql.ResultSet bindAndQuerySetval(
            PreparedStatement set, String seq, long val, boolean isCalled
    ) throws SQLException {
        set.setString(1, seq);
        set.setLong(2, val);
        set.setBoolean(3, isCalled);
        return set.executeQuery();
    }

    private static long queryMaxId(Connection conn, String table, String col) throws SQLException {
        try (var st = conn.createStatement(); var rs = st.executeQuery("SELECT MAX(" + col + ") FROM " + table)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > FIELD_LIMIT) throw new IOException("Invalid length");
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }
}
