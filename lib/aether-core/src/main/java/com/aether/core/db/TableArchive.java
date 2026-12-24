package com.aether.core.db;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

final class TableArchive {
    private static final int HEADER = 0x41544231;
    private static final int FIELD_LIMIT = 64 * 1024 * 1024;

    private TableArchive() {}

    private static void validate(List<String> tables) {
        if (new HashSet<>(tables).size() != tables.size() || tables.isEmpty()) throw new IllegalArgumentException("Table order");
        for (String name : tables) {
            if (!name.matches("[a-zA-Z_][a-zA-Z0-9_]*")) throw new IllegalArgumentException("Invalid table identifier");
        }
    }

    static void write(Connection connection, List<String> tables, OutputStream destination) {
        validate(tables);
        var out = new DataOutputStream(destination);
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
            case Float n -> real(out, n.doubleValue());
            case Double n -> real(out, n);
            case Integer n -> integer(out, n);
            case Long n -> integer(out, n);
            default -> throw new IOException("Unsupported column type");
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

    private static void bytes(DataOutputStream out, int tag, byte[] bytes) throws IOException {
        if (bytes.length > FIELD_LIMIT) throw new IOException("Oversized value");
        out.writeByte(tag);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static void restore(Connection connection, List<String> tables, InputStream source) {
        validate(tables);
        var in = new DataInputStream(source);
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
        } catch (SQLException ex) {
            throw new UncheckedSqlException(ex);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void insert(Connection conn, String table, DataInputStream in) throws IOException, SQLException {
        int count;
        try (var ps = conn.prepareStatement("SELECT * FROM " + table + " WHERE 1=0"); var rows = ps.executeQuery()) {
            ResultSetMetaData meta = rows.getMetaData();
            count = meta.getColumnCount();
            if (in.readInt() != count) throw new IOException("Column count mismatch");
            for (int i = 1; i <= count; i++) {
                if (!in.readUTF().equals(meta.getColumnName(i))) throw new IOException("Column mismatch");
            }
        }
        String params = String.join(",", Collections.nCopies(count, "?"));
        try (var ps = conn.prepareStatement("INSERT INTO " + table + " VALUES (" + params + ")")) {
            int marker;
            while ((marker = in.readUnsignedByte()) == 1) {
                for (int i = 1; i <= count; i++) readCell(in, ps, i);
                ps.executeUpdate();
            }
            if (marker != 0) throw new IOException("Invalid row marker");
        }
    }

    private static void readCell(DataInputStream in, PreparedStatement ps, int index) throws SQLException, IOException {
        switch (in.readUnsignedByte()) {
            case 0 -> ps.setObject(index, null);
            case 1 -> ps.setBytes(index, readBytes(in));
            case 2 -> ps.setString(index, new String(readBytes(in), StandardCharsets.UTF_8));
            case 3 -> ps.setLong(index, in.readLong());
            case 4 -> ps.setDouble(index, in.readDouble());
            default -> throw new IOException("Invalid value tag");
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
