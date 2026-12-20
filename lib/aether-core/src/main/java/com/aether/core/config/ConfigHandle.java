package com.aether.core.config;

import com.aether.core.kernel.Reloadable;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Atomic, two-phase {@link Reloadable} configuration handle holding an immutable typed snapshot {@code T}.
 */
public final class ConfigHandle<T> implements Reloadable, Supplier<T> {

    private final String name;
    private final Path file;
    private final @Nullable Supplier<@Nullable InputStream> defaultResource;
    private final Function<YamlSection, T> mapper;
    private final @Nullable Consumer<T> onCommit;
    private final AtomicReference<T> current;

    public ConfigHandle(
            String name,
            Path file,
            @Nullable Supplier<@Nullable InputStream> defaultResource,
            Function<YamlSection, T> mapper,
            @Nullable Consumer<T> onCommit
    ) {
        this.name = Objects.requireNonNull(name, "name");
        this.file = Objects.requireNonNull(file, "file");
        this.defaultResource = defaultResource;
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.onCommit = onCommit;
        T initial = loadFresh();
        this.current = new AtomicReference<>(initial);
    }

    public static <T> ConfigHandle<T> of(
            String name,
            Path file,
            @Nullable Supplier<@Nullable InputStream> defaultResource,
            Function<YamlSection, T> mapper
    ) {
        return new ConfigHandle<>(name, file, defaultResource, mapper, null);
    }

    @Override
    public T get() {
        return current.get();
    }

    public Path file() {
        return file;
    }

    @Override
    public String reloadName() {
        return name;
    }

    @Override
    public Prepared prepareReload() {
        T candidate = loadFresh();
        return () -> {
            current.set(candidate);
            if (onCommit != null) {
                onCommit.accept(candidate);
            }
        };
    }

    private T loadFresh() {
        YamlSection section = YamlLoader.loadOrCreate(file, defaultResource);
        return Objects.requireNonNull(mapper.apply(section), "Config mapper returned null for " + name);
    }
}
