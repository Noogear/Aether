package com.aether.core.config;

import com.aether.core.kernel.Reloadable;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Atomic, two-phase {@link Reloadable} configuration handle holding an immutable typed snapshot {@code T}.
 * Supports non-destructive default synchronization ({@link YamlSync.SyncMode}), environment interpolation
 * ({@link ConfigInterpolator}), and path/line-aware {@link ConfigDiagnostics}.
 */
public final class ConfigHandle<T> implements Reloadable, Supplier<T> {

    private record LoadOutcome<T>(T value, ConfigDiagnostics diagnostics, YamlSync.SyncResult syncResult) {}

    private final String name;
    private final Path file;
    private final @Nullable Supplier<@Nullable InputStream> defaultResource;
    private final YamlSync.SyncMode syncMode;
    private final int maxBackups;
    private final ConfigInterpolator interpolator;
    private final BiFunction<YamlSection, ConfigDiagnostics, T> mapper;
    private final @Nullable Consumer<T> onCommit;
    private final @Nullable Consumer<YamlSync.SyncResult> onSync;
    private final @Nullable Consumer<ConfigDiagnostics> onDiagnostics;
    private final AtomicReference<T> current;
    private final AtomicReference<ConfigDiagnostics> lastDiagnostics;
    private final AtomicReference<YamlSync.SyncResult> lastSyncResult;

    public ConfigHandle(
            String name,
            Path file,
            @Nullable Supplier<@Nullable InputStream> defaultResource,
            Function<YamlSection, T> mapper,
            @Nullable Consumer<T> onCommit
    ) {
        this(builder(name, file, mapper)
                .defaultResource(defaultResource)
                .onCommit(onCommit));
    }

    private ConfigHandle(Builder<T> b) {
        this.name = b.name;
        this.file = b.file;
        this.defaultResource = b.defaultResource;
        this.syncMode = b.syncMode;
        this.maxBackups = b.maxBackups;
        this.interpolator = b.interpolator;
        this.mapper = b.mapper;
        this.onCommit = b.onCommit;
        this.onSync = b.onSync;
        this.onDiagnostics = b.onDiagnostics;
        LoadOutcome<T> initial = loadFresh();
        this.current = new AtomicReference<>(initial.value());
        this.lastDiagnostics = new AtomicReference<>(initial.diagnostics());
        this.lastSyncResult = new AtomicReference<>(initial.syncResult());
        notifyAuxiliary(initial);
    }

    public static <T> ConfigHandle<T> of(
            String name,
            Path file,
            @Nullable Supplier<@Nullable InputStream> defaultResource,
            Function<YamlSection, T> mapper
    ) {
        return new ConfigHandle<>(name, file, defaultResource, mapper, null);
    }

    public static <T> Builder<T> builder(
            String name, Path file, BiFunction<YamlSection, ConfigDiagnostics, T> mapper
    ) {
        return new Builder<>(name, file, mapper);
    }

    public static <T> Builder<T> builder(String name, Path file, Function<YamlSection, T> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        return new Builder<>(name, file, (section, ignored) -> mapper.apply(section));
    }

    @Override public T get() { return current.get(); }
    public Path file() { return file; }
    public ConfigDiagnostics lastDiagnostics() { return lastDiagnostics.get(); }
    public YamlSync.SyncResult lastSyncResult() { return lastSyncResult.get(); }
    @Override public String reloadName() { return name; }

    @Override
    public Prepared prepareReload() {
        LoadOutcome<T> candidate = loadFresh();
        return () -> {
            current.set(candidate.value());
            lastDiagnostics.set(candidate.diagnostics());
            lastSyncResult.set(candidate.syncResult());
            notifyAuxiliary(candidate);
            if (onCommit != null) {
                onCommit.accept(candidate.value());
            }
        };
    }

    private LoadOutcome<T> loadFresh() {
        YamlSync.SyncResult sync = YamlSync.syncFile(file, defaultResource, syncMode, maxBackups);
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        String source = file.getFileName() != null ? file.getFileName().toString() : file.toString();
        YamlSection section = YamlLoader.loadFile(source, file, YamlLoadOptions.of(interpolator, true), diagnostics);
        T value = null;
        boolean syntaxBlocked = section.isEmpty() && diagnostics.hasErrors();
        if (!syntaxBlocked) {
            value = mapper.apply(section, diagnostics);
        }
        diagnostics.throwIfErrors(name);
        T resolved = Objects.requireNonNull(value, "Config mapper returned null for " + name);
        return new LoadOutcome<>(resolved, diagnostics, sync);
    }

    private void notifyAuxiliary(LoadOutcome<T> outcome) {
        if (onSync != null && outcome.syncResult().modified()) {
            onSync.accept(outcome.syncResult());
        }
        if (onDiagnostics != null && !outcome.diagnostics().isEmpty()) {
            onDiagnostics.accept(outcome.diagnostics());
        }
    }

    public static final class Builder<T> {
        private final String name;
        private final Path file;
        private final BiFunction<YamlSection, ConfigDiagnostics, T> mapper;
        private @Nullable Supplier<@Nullable InputStream> defaultResource;
        private YamlSync.SyncMode syncMode = YamlSync.SyncMode.CREATE_ONLY;
        private int maxBackups = YamlSync.DEFAULT_MAX_BACKUPS;
        private ConfigInterpolator interpolator = ConfigInterpolator.ENV;
        private @Nullable Consumer<T> onCommit;
        private @Nullable Consumer<YamlSync.SyncResult> onSync;
        private @Nullable Consumer<ConfigDiagnostics> onDiagnostics;

        private Builder(String name, Path file, BiFunction<YamlSection, ConfigDiagnostics, T> mapper) {
            this.name = Objects.requireNonNull(name, "name");
            this.file = Objects.requireNonNull(file, "file");
            this.mapper = Objects.requireNonNull(mapper, "mapper");
        }

        public Builder<T> defaultResource(@Nullable Supplier<@Nullable InputStream> defaultResource) {
            this.defaultResource = defaultResource;
            return this;
        }

        public Builder<T> syncMode(YamlSync.SyncMode syncMode) {
            this.syncMode = Objects.requireNonNull(syncMode, "syncMode");
            return this;
        }

        public Builder<T> maxBackups(int maxBackups) {
            this.maxBackups = Math.max(1, maxBackups);
            return this;
        }

        public Builder<T> interpolator(ConfigInterpolator interpolator) {
            this.interpolator = Objects.requireNonNull(interpolator, "interpolator");
            return this;
        }

        public Builder<T> onCommit(@Nullable Consumer<T> onCommit) {
            this.onCommit = onCommit;
            return this;
        }

        public Builder<T> onSync(@Nullable Consumer<YamlSync.SyncResult> onSync) {
            this.onSync = onSync;
            return this;
        }

        public Builder<T> onDiagnostics(@Nullable Consumer<ConfigDiagnostics> onDiagnostics) {
            this.onDiagnostics = onDiagnostics;
            return this;
        }

        public ConfigHandle<T> build() {
            return new ConfigHandle<>(this);
        }
    }
}
