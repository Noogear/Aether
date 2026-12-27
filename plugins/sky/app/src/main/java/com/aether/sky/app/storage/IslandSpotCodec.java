package com.aether.sky.app.storage;

import com.aether.sky.api.IslandSpot;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/** Versioned binary codecs for island homes and spots. */
public final class IslandSpotCodec {
    private static final int MAGIC = 0x534B;
    private static final int VERSION = 1;

    @FunctionalInterface
    private interface Writer { void write(DataOutputStream out) throws IOException; }

    private IslandSpotCodec() {}

    public static void writeSpot(DataOutputStream out, IslandSpot home) throws IOException {
        out.writeUTF(home.world());
        out.writeDouble(home.x());
        out.writeDouble(home.y());
        out.writeDouble(home.z());
        out.writeFloat(home.yaw());
        out.writeFloat(home.pitch());
    }

    public static IslandSpot readSpot(DataInputStream in) throws IOException {
        return new IslandSpot(in.readUTF(), in.readDouble(), in.readDouble(), in.readDouble(), in.readFloat(), in.readFloat());
    }

    public static byte[] encodeHomes(Map<String, IslandSpot> homes) {
        return write(out -> {
            out.writeShort(MAGIC);
            out.writeByte(VERSION);
            out.writeInt(homes.size());
            for (var entry : homes.entrySet()) {
                out.writeUTF(entry.getKey());
                writeSpot(out, entry.getValue());
            }
        });
    }

    public static void decodeHomes(byte[] bytes, Map<String, IslandSpot> homes) {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            verifyHeader(in);
            int count = in.readInt();
            if (count < 0 || count > 10_000) throw new IOException("Invalid home count");
            for (int i = 0; i < count; i++) {
                String name = in.readUTF();
                var spot = readSpot(in);
                if (homes.putIfAbsent(name, spot) != null) throw new IOException("Duplicate home");
            }
            if (in.available() != 0) throw new IOException("Trailing home data");
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void verifyHeader(DataInputStream in) throws IOException {
        if (in.readUnsignedShort() != MAGIC || in.readUnsignedByte() != VERSION) {
            throw new IOException("Invalid IslandSpotCodec header");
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
