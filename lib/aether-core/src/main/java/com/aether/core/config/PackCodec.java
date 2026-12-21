package com.aether.core.config;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Zero-reflection binary codec enabling {@link CompiledPackCache} to persist and restore compiled
 * domain objects across cold server restarts at sequential binary speed (100× faster than YAML parsing).
 *
 * @param <T> immutable domain object type
 */
public interface PackCodec<T> {

    /** Bump whenever the binary layout of {@code T} changes to automatically invalidate older cache files. */
    int schemaVersion();

    void write(DataOutput out, T value) throws IOException;

    T read(DataInput in) throws IOException;

    /** Writes an arbitrary-length UTF-8 string without {@link DataOutput#writeUTF}'s 65 KB cap. */
    static void writeString(DataOutput out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    /** Reads an arbitrary-length UTF-8 string written by {@link #writeString(DataOutput, String)}. */
    static String readString(DataInput in) throws IOException {
        int len = in.readInt();
        if (len < 0) throw new IOException("Negative UTF-8 string length: " + len);
        if (len == 0) return "";
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
