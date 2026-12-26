package com.aether.core.config;

import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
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
    private final BiFunction<YamlSection, ConfigDiagnostics, @Nullable T> mapper;
    private final @Nullable Consumer<T> onCommit;
    private final @Nullable Consumer<YamlSync.SyncResult> onSync;
    private final @Nullable Consumer<ConfigDiagnostics> onDiagnostics;
    private final StageId stage;
    private final Set<StageId> dependsOn;
    private final AtomicReference<LoadOutcome<T>> current;
    private final java.util.function.BiConsumer<T, T> validateReload;
    private final @Nullable Consumer<T> afterCommit;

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
        this.stage = b.stage;
        this.dependsOn = b.dependsOn;
        LoadOutcome<T> initial = loadFresh();
        this.current = new AtomicReference<>(initial);
        this.validateReload = b.validateReload;
        this.afterCommit = b.afterCommit;
        notifyAuxiliary(initial);
    }

    public static <T> Builder<T> builder(
            String name, Path file, BiFunction<YamlSection, ConfigDiagnostics, @Nullable T> mapper
    ) {
        return new Builder<>(name, file, mapper);
    }

    /** Creates a reloadable handle decoded by a declarative {@link YamlCodec}. */
    public static <T> Builder<T> ofCodec(String name, Path file, YamlCodec<T> codec) {
        Objects.requireNonNull(codec, "codec");
        return new Builder<>(name, file, codec::decode);
    }

    @Override public T get() { return current.get().value(); }
    public Path file() { return file; }
    public ConfigDiagnostics lastDiagnostics() { return current.get().diagnostics(); }
    public YamlSync.SyncResult lastSyncResult() { return current.get().syncResult(); }
    @Override public String reloadName() { return name; }
    @Override public StageId stage() { return stage; }
    @Override public Set<StageId> dependsOn() { return dependsOn; }

    @Override
    public Prepared prepareReload() {
        LoadOutcome<T> candidate = loadFresh();
        var previous = current.get();
        validateReload.accept(previous.value(), candidate.value());
        return new Prepared() {
            @Override public void commit() { bind(candidate); }
            @Override public void rollback() { bind(previous); }
            @Override public void afterCommit() {
                notifyAuxiliary(candidate);
                if (afterCommit != null) afterCommit.accept(candidate.value());
            }

            private void bind(LoadOutcome<T> outcome) {
                current.set(outcome);
                if (onCommit != null) onCommit.accept(outcome.value());
            }
        };
    }

    private LoadOutcome<T> loadFresh() {
        YamlSync.SyncResult sync = YamlSync.syncFile(file, defaultResource, syncMode, maxBackups);
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        String source = file.getFileName() != null ? file.getFileName().toString() : file.toString();
        YamlSection section = syncMode == YamlSync.SyncMode.NONE
                ? YamlLoader.loadFileIfExists(source, file, new YamlLoadOptions(interpolator, true), diagnostics)
                : YamlLoader.loadFile(source, file, new YamlLoadOptions(interpolator, true), diagnostics);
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

    /** Fluent builder for configuring and loading a {@link ConfigHandle}. */
    public static final class Builder<T> {
        private final String name;
        private final Path file;
        private final BiFunction<YamlSection, ConfigDiagnostics, @Nullable T> mapper;
        private @Nullable Supplier<@Nullable InputStream> defaultResource;
        private YamlSync.SyncMode syncMode = YamlSync.SyncMode.CREATE_ONLY;
        private int maxBackups = YamlSync.DEFAULT_MAX_BACKUPS;
        private ConfigInterpolator interpolator = ConfigInterpolator.ENV;
        private @Nullable Consumer<T> onCommit;
        private @Nullable Consumer<T> afterCommit;
        private java.util.function.BiConsumer<T, T> validateReload = (old, next) -> {};
        private @Nullable Consumer<YamlSync.SyncResult> onSync;
        private @Nullable Consumer<ConfigDiagnostics> onDiagnostics;
        private StageId stage = StageId.CORE_CONFIG;
        private Set<StageId> dependsOn = Set.of();

        private Builder(String name, Path file, BiFunction<YamlSection, ConfigDiagnostics, @Nullable T> mapper) {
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
            if (maxBackups < 1) {
                throw new IllegalArgumentException("maxBackups must be >= 1: " + maxBackups);
            }
            this.maxBackups = maxBackups;
            return this;
        }

        public Builder<T> interpolator(ConfigInterpolator interpolator) {
            this.interpolator = Objects.requireNonNull(interpolator, "interpolator");
            return this;
        }

        public Builder<T> validateReload(java.util.function.BiConsumer<T, T> validator) {
            validateReload = Objects.requireNonNull(validator);
            return this;
        }

        public Builder<T> afterCommit(Consumer<T> callback) {
            afterCommit = callback;
            return this;
        }

        /** Rebinds the live value, including the previous value on rollback. */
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

        public Builder<T> stage(StageId stage) {
            this.stage = Objects.requireNonNull(stage, "stage");
            return this;
        }

        public Builder<T> dependsOn(StageId... stages) {
            this.dependsOn = Set.of(Objects.requireNonNull(stages, "stages"));
            return this;
        }

        public Builder<T> dependsOn(Collection<StageId> stages) {
            this.dependsOn = Set.copyOf(Objects.requireNonNull(stages, "stages"));
            return this;
        }

        public ConfigHandle<T> build() {
            return new ConfigHandle<>(this);
        }
    }
}
