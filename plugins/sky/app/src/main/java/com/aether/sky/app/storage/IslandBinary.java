package com.aether.sky.app.storage;

import com.aether.sky.api.IslandSpot;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

/** Versioned binary codecs for homes and dirty chunks. */
public final class IslandBinary {
    private static final int MAGIC = 0x534B;
    private static final int VERSION = 1;

    @FunctionalInterface
    private interface Writer { void write(DataOutputStream out) throws IOException; }

    private IslandBinary() {}

    static void spot(DataOutputStream out, IslandSpot home) throws IOException {
        out.writeUTF(home.world());
        out.writeDouble(home.x());
        out.writeDouble(home.y());
        out.writeDouble(home.z());
        out.writeFloat(home.yaw());
        out.writeFloat(home.pitch());
    }

    static IslandSpot spot(DataInputStream in) throws IOException {
        return new IslandSpot(in.readUTF(), in.readDouble(), in.readDouble(), in.readDouble(), in.readFloat(), in.readFloat());
    }

    public static byte[] homes(Map<String, IslandSpot> homes) {
        return write(out -> {
            out.writeShort(MAGIC);
            out.writeByte(VERSION);
            out.writeInt(homes.size());
            for (var entry : homes.entrySet()) {
                out.writeUTF(entry.getKey());
                spot(out, entry.getValue());
            }
        });
    }

    public static void homes(byte @Nullable [] bytes, Map<String, IslandSpot> homes) {
        if (bytes == null || bytes.length == 0) return;
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            verifyHeader(in);
            int count = in.readInt();
            if (count < 0 || count > 10_000) throw new IOException("Invalid home count");
            for (int i = 0; i < count; i++) {
                String name = in.readUTF();
                var spot = spot(in);
                if (homes.putIfAbsent(name, spot) != null) throw new IOException("Duplicate home");
            }
            if (in.available() != 0) throw new IOException("Trailing home data");
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public static byte[] chunks(Map<String, LongOpenHashSet> data) {
        return write(out -> {
            out.writeShort(MAGIC);
            out.writeByte(VERSION);
            for (var entry : data.entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeInt(entry.getValue().size());
                var keys = entry.getValue().iterator();
                while (keys.hasNext()) out.writeLong(keys.nextLong());
            }
        });
    }

    public static Map<String, LongOpenHashSet> chunks(byte @Nullable [] bytes) {
        Map<String, LongOpenHashSet> chunks = new HashMap<>();
        if (bytes == null || bytes.length == 0) return chunks;
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            verifyHeader(in);
            while (in.available() > 0) {
                String name = in.readUTF();
                int length = in.readInt();
                if (length < 0 || length > in.available() / 8) throw new IOException("Invalid dirty chunk count");
                var set = new LongOpenHashSet(length);
                for (int i = 0; i < length; i++) set.add(in.readLong());
                if (chunks.putIfAbsent(name, set) != null) throw new IOException("Duplicate dirty world");
            }
            return chunks;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void verifyHeader(DataInputStream in) throws IOException {
        if (in.readUnsignedShort() != MAGIC || in.readUnsignedByte() != VERSION) {
            throw new IOException("Invalid IslandBinary header");
        }
    }

    private static byte[] write(Writer writer) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            writer.write(out);
            return buffer.toByteArray();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
