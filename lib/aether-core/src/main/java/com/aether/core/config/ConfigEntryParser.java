package com.aether.core.config;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Shared parser mapping a single YAML file inside a directory pack ({@link ConfigDirectoryHandle}
 * or {@link LazyConfigDirectory}) into an immutable domain object {@code T}.
 *
 * @param <T> immutable domain entry type
 */
@FunctionalInterface
public interface ConfigEntryParser<T> {

    /**
     * Parses one YAML file into {@code T}, recording any validation issues into {@code diagnostics}.
     * Returning {@code null} cleanly skips disabled entries (e.g. {@code enabled: false}).
     */
    @Nullable T parse(String entryId, YamlSection root, ConfigDiagnostics diagnostics);

    /** Adapts a declarative {@link YamlCodec} directly into a {@link ConfigEntryParser}. */
    static <T> ConfigEntryParser<T> ofCodec(YamlCodec<T> codec) {
        Objects.requireNonNull(codec, "codec");
        return (entryId, root, diagnostics) -> codec.decode(root, diagnostics);
    }
}
