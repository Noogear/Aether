package com.aether.core.config;

import com.aether.core.config.CompiledPackCache.SnapshotEntry;
import com.aether.core.config.ConfigDirectoryScanner.ScannedFile;
import com.aether.core.io.AtomicFiles;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import org.jspecify.annotations.Nullable;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Two-phase atomic {@link Reloadable} directory configuration pack loader.
 * Combines parallel single-stat directory discovery, {@code (mtime, size)} incremental reload
 * caching, fixed-worker multi-core YAML parsing, and optional persistent binary snapshots for
 * cold server restarts.
 *
 * @param <T> immutable domain entry parsed from each YAML file
 */
public final class ConfigDirectoryHandle<T> implements Reloadable, Supplier<Map<String, T>> {

    private static final int DEFAULT_PARALLELISM = Math.min(8, Math.max(2, Runtime.getRuntime().availableProcessors()));
    private static final System.Logger LOG = System.getLogger(ConfigDirectoryHandle.class.getName());

    /** Parser mapping one YAML file in a directory pack into {@code T}; returning {@code null} skips disabled entries. */
    @FunctionalInterface
    public interface EntryParser<T> {
        @Nullable T parse(String entryId, YamlSection root, ConfigDiagnostics diagnostics);

        static <T> EntryParser<T> ofCodec(YamlCodec<T> codec) {
            Objects.requireNonNull(codec, "codec");
            return (entryId, root, diagnostics) -> codec.decode(root, diagnostics);
        }
    }

    /** Optional binary codec persisting compiled pack entries across restarts without re-parsing YAML. */
    public interface BinaryCodec<T> {
        int schemaVersion();
        void write(DataOutput out, T value) throws IOException;
        T read(DataInput in) throws IOException;

        static void writeString(DataOutput out, String value) throws IOException {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            out.writeInt(bytes.length);
            out.write(bytes);
        }

        static String readString(DataInput in) throws IOException {
            int len = in.readInt();
            if (len < 0) throw new IOException("Negative UTF-8 string length: " + len);
            if (len == 0) return "";
            byte[] bytes = new byte[len];
            in.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    /** Failure-handling policy applied when one or more files in a directory pack fail validation. */
    public enum ErrorPolicy {
        /** Abort the entire reload if any file fails syntax, interpolation, or validation (atomic). */
        FAIL_FAST_ALL,
        /** Load all valid files, skip files with errors, and report all issues via diagnostics. */
        SKIP_INVALID
    }

    private record CachedEntry<T>(
            long lastModifiedMillis, long size, String entryId, @Nullable T value,
            List<ConfigDiagnostics.Entry> warnings, boolean persistable
    ) {}

    private record FileResult<T>(
            ScannedFile file, @Nullable T value, ConfigDiagnostics diagnostics, boolean fromCache, boolean persistable
    ) {}

    private record PackCacheConfig<T>(Path file, BinaryCodec<T> codec) {}

    private record StagedCache(Path stagedFile, Path targetFile) {}

    private record LoadOutcome<T>(
            Map<String, T> entries, Map<String, CachedEntry<T>> nextCache, ConfigDiagnostics diagnostics,
            Map<String, YamlSync.SyncResult> syncResults, int cacheHits, int parsedFiles, boolean diskDirty
    ) {}

    private final String name;
    private final Path directory;
    private final EntryParser<T> parser;
    private final boolean recursive, incrementalReload, trackSpans;
    private final YamlSync.SyncMode syncMode;
    private final int maxBackups, parallelism;
    private final ConfigInterpolator interpolator;
    private final ErrorPolicy errorPolicy;
    private final @Nullable Executor ioExecutor;
    private final @Nullable PackCacheConfig<T> packCache;
    private final Map<String, Supplier<@Nullable InputStream>> defaultFiles;
    private final @Nullable Consumer<Map<String, T>> onCommit;
    private final @Nullable BiConsumer<String, YamlSync.SyncResult> onSync;
    private final @Nullable Consumer<ConfigDiagnostics> onDiagnostics;
    private final StageId stage;
    private final Set<StageId> dependsOn;
    private final AtomicReference<Map<String, T>> current;
    private final AtomicReference<Map<String, CachedEntry<T>>> cache = new AtomicReference<>(Map.of());
    private final AtomicReference<ConfigDiagnostics> lastDiagnostics;
    private volatile int lastCacheHits, lastParsedFiles;

    private ConfigDirectoryHandle(Builder<T> b) {
        this.name = b.name;
        this.directory = b.directory;
        this.parser = b.parser;
        this.recursive = b.recursive;
        this.syncMode = b.syncMode;
        this.maxBackups = b.maxBackups;
        this.interpolator = b.interpolator;
        this.errorPolicy = b.errorPolicy;
        this.incrementalReload = b.incrementalReload && b.interpolator.isCacheStable();
        this.trackSpans = b.trackSpans;
        this.parallelism = b.parallelism;
        this.ioExecutor = b.ioExecutor;
        this.packCache = b.packCache;
        this.defaultFiles = Map.copyOf(b.defaultFiles);
        this.onCommit = b.onCommit;
        this.onSync = b.onSync;
        this.onDiagnostics = b.onDiagnostics;
        this.stage = b.stage;
        this.dependsOn = b.dependsOn;
        hydrateDiskCache();
        LoadOutcome<T> initial = loadFresh();
        this.current = new AtomicReference<>(initial.entries());
        this.cache.set(initial.nextCache());
        this.lastDiagnostics = new AtomicReference<>(initial.diagnostics());
        this.lastCacheHits = initial.cacheHits();
        this.lastParsedFiles = initial.parsedFiles();
        StagedCache initialStaged = stageDiskCacheIfNeeded(initial);
        if (initialStaged != null) commitStagedCache(initialStaged);
        notifyAuxiliary(initial);
    }

    public static <T> Builder<T> builder(String name, Path directory, EntryParser<T> parser) {
        return new Builder<>(name, directory, parser);
    }

    /** Creates a reloadable directory pack handle decoded by a declarative {@link YamlCodec}. */
    public static <T> Builder<T> ofCodec(String name, Path directory, YamlCodec<T> codec) {
        return new Builder<>(name, directory, EntryParser.ofCodec(codec));
    }

    @Override public Map<String, T> get() { return current.get(); }
    public @Nullable T find(String id) { return current.get().get(Objects.requireNonNull(id, "id")); }
    public int size() { return current.get().size(); }
    public Path directory() { return directory; }
    public ConfigDiagnostics lastDiagnostics() { return lastDiagnostics.get(); }
    public int lastCacheHits() { return lastCacheHits; }
    public int lastParsedFiles() { return lastParsedFiles; }
    @Override public String reloadName() { return name; }
    @Override public StageId stage() { return stage; }
    @Override public Set<StageId> dependsOn() { return dependsOn; }

    public void invalidateCache() {
        cache.set(Map.of());
        if (packCache != null) AtomicFiles.deleteQuietly(packCache.file());
    }

    @Override
    public Prepared prepareReload() {
        LoadOutcome<T> candidate = loadFresh();
        StagedCache stagedCache = stageDiskCacheIfNeeded(candidate);
        return new Prepared() {
            @Override public void commit() {
                current.set(candidate.entries());
                cache.set(candidate.nextCache());
                lastDiagnostics.set(candidate.diagnostics());
                lastCacheHits = candidate.cacheHits();
                lastParsedFiles = candidate.parsedFiles();
                if (stagedCache != null) commitStagedCache(stagedCache);
                notifyAuxiliary(candidate);
                if (onCommit != null) onCommit.accept(candidate.entries());
            }
            @Override public void abort() { if (stagedCache != null) AtomicFiles.deleteQuietly(stagedCache.stagedFile()); }
        };
    }

    @SuppressWarnings("unchecked")
    private LoadOutcome<T> loadFresh() {
        Map<String, YamlSync.SyncResult> syncResults = syncDefaultPack();
        List<ScannedFile> files = ConfigDirectoryScanner.scanAll(directory, recursive, parallelism, ioExecutor);
        Map<String, CachedEntry<T>> prevCache = incrementalReload ? cache.get() : Map.of();
        Set<String> syncedPaths = syncResults.keySet();
        long nowMillis = System.currentTimeMillis();
        FileResult<T>[] results = (FileResult<T>[]) new FileResult<?>[files.size()];
        ConfigDirectoryScanner.runIndexedParallel(
                files.size(), parallelism, ioExecutor,
                idx -> processFile(files.get(idx), prevCache, syncedPaths, nowMillis),
                results
        );
        return assembleOutcome(results, prevCache.size(), syncResults);
    }

    private FileResult<T> processFile(
            ScannedFile file, Map<String, CachedEntry<T>> prevCache, Set<String> syncedPaths, long nowMillis
    ) {
        CachedEntry<T> hit = prevCache.get(file.relativePath());
        if (hit != null && !syncedPaths.contains(file.relativePath())
                && CompiledPackCache.isFreshFingerprint(
                        hit.lastModifiedMillis(), hit.size(), file.lastModifiedMillis(), file.size(), nowMillis)) {
            ConfigDiagnostics replayDiag = new ConfigDiagnostics();
            List<ConfigDiagnostics.Entry> warnings = hit.warnings();
            for (int i = 0, n = warnings.size(); i < n; i++) {
                replayDiag.addEntry(warnings.get(i));
            }
            return new FileResult<>(file, hit.value(), replayDiag, true, hit.persistable());
        }
        ConfigDiagnostics fileDiag = new ConfigDiagnostics();
        YamlSection section = YamlLoader.loadFile(
                file.relativePath(), file.path(), new YamlLoadOptions(interpolator, trackSpans), fileDiag
        );
        T parsed = (section.isEmpty() && fileDiag.hasErrors()) ? null : parser.parse(file.entryId(), section, fileDiag);
        boolean persistable = !section.wasInterpolated() && fileDiag.isEmpty();
        return new FileResult<>(file, parsed, fileDiag, false, persistable);
    }

    private LoadOutcome<T> assembleOutcome(FileResult<T>[] results, int prevCacheSize, Map<String, YamlSync.SyncResult> syncResults) {
        ConfigDiagnostics packDiag = new ConfigDiagnostics();
        Map<String, T> loaded = new LinkedHashMap<>(results.length);
        Map<String, CachedEntry<T>> nextCache = incrementalReload ? new LinkedHashMap<>(results.length) : Map.of();
        int hits = 0, parsed = 0;
        for (FileResult<T> r : results) {
            if (r.fromCache()) {
                hits++;
            } else {
                parsed++;
            }
            String id = r.file().entryId();
            if (loaded.containsKey(id)) {
                packDiag.error(SourceSpan.ofSource(r.file().relativePath()), "", "Duplicate config pack entry ID '" + id + "'");
                continue;
            }
            packDiag.merge(r.diagnostics());
            if (!r.diagnostics().hasErrors()) {
                if (r.value() != null) loaded.put(id, r.value());
                if (incrementalReload) nextCache.put(r.file().relativePath(), new CachedEntry<>(
                        r.file().lastModifiedMillis(), r.file().size(), id, r.value(), r.diagnostics().warnings(), r.persistable()));
            }
        }
        if (errorPolicy == ErrorPolicy.FAIL_FAST_ALL) packDiag.throwIfErrors(name);
        return new LoadOutcome<>(Collections.unmodifiableMap(loaded),
                incrementalReload ? Collections.unmodifiableMap(nextCache) : Map.of(),
                packDiag, syncResults, hits, parsed, parsed > 0 || nextCache.size() != prevCacheSize);
    }

    private void notifyAuxiliary(LoadOutcome<T> outcome) {
        if (onSync != null) for (var e : outcome.syncResults().entrySet()) onSync.accept(e.getKey(), e.getValue());
        if (onDiagnostics != null && !outcome.diagnostics().isEmpty()) onDiagnostics.accept(outcome.diagnostics());
    }

    private void hydrateDiskCache() {
        if (!incrementalReload || packCache == null) return;
        Map<String, SnapshotEntry<T>> restored = CompiledPackCache.load(packCache.file(), packCache.codec());
        if (restored.isEmpty()) return;
        Map<String, CachedEntry<T>> hydrated = new LinkedHashMap<>(restored.size());
        for (SnapshotEntry<T> e : restored.values()) {
            hydrated.put(e.relativePath(), new CachedEntry<>(e.lastModifiedMillis(), e.size(), e.entryId(), e.value(), List.of(), true));
        }
        cache.set(Collections.unmodifiableMap(hydrated));
    }

    private @Nullable StagedCache stageDiskCacheIfNeeded(LoadOutcome<T> outcome) {
        if (!incrementalReload || packCache == null) return null;
        if (!outcome.diskDirty() && Files.isRegularFile(packCache.file())) return null;
        List<SnapshotEntry<T>> snapshot = new ArrayList<>(outcome.nextCache().size());
        for (var e : outcome.nextCache().entrySet()) {
            CachedEntry<T> c = e.getValue();
            if (c.persistable()) snapshot.add(new SnapshotEntry<>(e.getKey(), c.entryId(), c.lastModifiedMillis(), c.size(), c.value()));
        }
        Path staged = CompiledPackCache.stageAtomic(packCache.file(), packCache.codec(), snapshot);
        return staged != null ? new StagedCache(staged, packCache.file()) : null;
    }

    private static void commitStagedCache(StagedCache staged) {
        try {
            AtomicFiles.commitStaged(staged.stagedFile(), staged.targetFile());
        } catch (IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "Failed committing compiled pack cache " + staged.targetFile(), ex);
            AtomicFiles.deleteQuietly(staged.stagedFile());
        }
    }

    private Map<String, YamlSync.SyncResult> syncDefaultPack() {
        if (syncMode == YamlSync.SyncMode.NONE || defaultFiles.isEmpty()) return Map.of();
        if (syncMode != YamlSync.SyncMode.MERGE_MISSING && ConfigDirectoryScanner.hasAnyYamlFile(directory, recursive)) return Map.of();
        Map<String, YamlSync.SyncResult> results = new LinkedHashMap<>();
        for (var entry : defaultFiles.entrySet()) {
            YamlSync.SyncResult res = YamlSync.syncFile(directory.resolve(entry.getKey()), entry.getValue(), syncMode, maxBackups);
            if (res.modified()) results.put(entry.getKey(), res);
        }
        return results;
    }

    /** Fluent builder for configuring and loading a {@link ConfigDirectoryHandle}. */
    public static final class Builder<T> {
        private final String name;
        private final Path directory;
        private final EntryParser<T> parser;
        private boolean recursive = true, incrementalReload = true, trackSpans = true;
        private YamlSync.SyncMode syncMode = YamlSync.SyncMode.CREATE_ONLY;
        private int maxBackups = YamlSync.DEFAULT_MAX_BACKUPS, parallelism = DEFAULT_PARALLELISM;
        private ConfigInterpolator interpolator = ConfigInterpolator.ENV;
        private ErrorPolicy errorPolicy = ErrorPolicy.FAIL_FAST_ALL;
        private @Nullable Executor ioExecutor;
        private @Nullable PackCacheConfig<T> packCache;
        private final Map<String, Supplier<@Nullable InputStream>> defaultFiles = new LinkedHashMap<>();
        private @Nullable Consumer<Map<String, T>> onCommit;
        private @Nullable BiConsumer<String, YamlSync.SyncResult> onSync;
        private @Nullable Consumer<ConfigDiagnostics> onDiagnostics;
        private StageId stage = StageId.DOMAIN_CONTENT;
        private Set<StageId> dependsOn = Set.of();

        private Builder(String name, Path directory, EntryParser<T> parser) {
            this.name = Objects.requireNonNull(name, "name");
            this.directory = Objects.requireNonNull(directory, "directory");
            this.parser = Objects.requireNonNull(parser, "parser");
        }

        public Builder<T> recursive(boolean recursive) { this.recursive = recursive; return this; }
        public Builder<T> syncMode(YamlSync.SyncMode syncMode) { this.syncMode = Objects.requireNonNull(syncMode, "syncMode"); return this; }
        public Builder<T> maxBackups(int maxBackups) {
            if (maxBackups < 1) throw new IllegalArgumentException("maxBackups must be >= 1: " + maxBackups);
            this.maxBackups = maxBackups;
            return this;
        }
        public Builder<T> interpolator(ConfigInterpolator interpolator) { this.interpolator = Objects.requireNonNull(interpolator, "interpolator"); return this; }
        public Builder<T> errorPolicy(ErrorPolicy errorPolicy) { this.errorPolicy = Objects.requireNonNull(errorPolicy, "errorPolicy"); return this; }
        public Builder<T> incrementalReload(boolean enabled) { this.incrementalReload = enabled; return this; }
        public Builder<T> trackSpans(boolean enabled) { this.trackSpans = enabled; return this; }
        public Builder<T> parallelism(int workers) {
            if (workers < 1) throw new IllegalArgumentException("parallelism must be >= 1: " + workers);
            this.parallelism = workers;
            return this;
        }
        public Builder<T> ioExecutor(@Nullable Executor executor) { this.ioExecutor = executor; return this; }
        public Builder<T> compiledCache(BinaryCodec<T> codec) { return compiledCache(directory.resolve(".cache/pack.bin"), codec); }
        public Builder<T> compiledCache(Path cacheFile, BinaryCodec<T> codec) {
            this.packCache = new PackCacheConfig<>(
                    Objects.requireNonNull(cacheFile, "cacheFile"),
                    Objects.requireNonNull(codec, "codec")
            );
            return this;
        }
        public Builder<T> defaultFile(String relativePath, Supplier<@Nullable InputStream> resource) {
            this.defaultFiles.put(Objects.requireNonNull(relativePath, "relativePath").replace('\\', '/'), Objects.requireNonNull(resource, "resource"));
            return this;
        }
        public Builder<T> defaultFiles(Map<String, Supplier<@Nullable InputStream>> files) {
            for (var e : Objects.requireNonNull(files, "files").entrySet()) defaultFile(e.getKey(), e.getValue());
            return this;
        }
        public Builder<T> onCommit(@Nullable Consumer<Map<String, T>> onCommit) { this.onCommit = onCommit; return this; }
        public Builder<T> onSync(@Nullable BiConsumer<String, YamlSync.SyncResult> onSync) { this.onSync = onSync; return this; }
        public Builder<T> onDiagnostics(@Nullable Consumer<ConfigDiagnostics> onDiagnostics) { this.onDiagnostics = onDiagnostics; return this; }
        public Builder<T> stage(StageId stage) { this.stage = Objects.requireNonNull(stage, "stage"); return this; }
        public Builder<T> dependsOn(StageId... stages) { this.dependsOn = Set.of(Objects.requireNonNull(stages, "stages")); return this; }
        public Builder<T> dependsOn(Collection<StageId> stages) { this.dependsOn = Set.copyOf(Objects.requireNonNull(stages, "stages")); return this; }
        public ConfigDirectoryHandle<T> build() { return new ConfigDirectoryHandle<>(this); }
    }
}
