package com.aether.core.config;

import com.aether.core.kernel.Reloadable;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * O(1) cold-start, bounded-memory lazy directory config view powered by Caffeine single-flight LRU.
 * Performs zero directory scanning at startup or reload and coalesces concurrent cold reads for the
 * same entry ID into one disk load (pin-free on Java 25 virtual threads via JEP 491).
 *
 * @param <T> immutable domain entry parsed from a single YAML file
 */
public final class LazyConfigDirectory<T> implements Reloadable {

    private static final long DEFAULT_MAX_CACHED = 4_096L;
    private static final long ABSENT_TTL_NANOS = TimeUnit.SECONDS.toNanos(5L);

    private record CachedSlot<T>(boolean present, long lastModifiedMillis, long size, @Nullable T value) {
        static <T> CachedSlot<T> absent() { return new CachedSlot<>(false, 0L, 0L, null); }
    }

    private record ResolvedFile(Path path, BasicFileAttributes attrs) {}

    private final String name;
    private final Path rootDir;
    private final Path normalizedRoot;
    private final ConfigEntryParser<T> parser;
    private final @Nullable Function<String, Path> pathResolver;
    private final ConfigInterpolator interpolator;
    private final boolean trackSpans;
    private final boolean revalidateOnRead;
    private final boolean failOnError;
    private final @Nullable Consumer<ConfigDiagnostics> onDiagnostics;
    private final Cache<String, CachedSlot<T>> cache;

    private LazyConfigDirectory(Builder<T> b) {
        this.name = b.name;
        this.rootDir = b.directory;
        this.normalizedRoot = b.directory.toAbsolutePath().normalize();
        this.parser = b.parser;
        this.pathResolver = b.pathResolver;
        this.interpolator = b.interpolator;
        this.trackSpans = b.trackSpans;
        this.revalidateOnRead = b.revalidateOnRead;
        this.failOnError = b.failOnError;
        this.onDiagnostics = b.onDiagnostics;
        long presentTtlNanos = b.expireAfterAccess != null ? b.expireAfterAccess.toNanos() : Long.MAX_VALUE;
        this.cache = Caffeine.newBuilder()
                .maximumSize(b.maxCachedEntries)
                .expireAfter(new SlotExpiry<T>(presentTtlNanos))
                .build();
    }

    public static <T> Builder<T> builder(String name, Path directory, ConfigEntryParser<T> parser) {
        return new Builder<>(name, directory, parser);
    }

    /** Creates a lazy directory handle decoded by a declarative {@link YamlCodec}. */
    public static <T> Builder<T> ofCodec(String name, Path directory, YamlCodec<T> codec) {
        return new Builder<>(name, directory, ConfigEntryParser.ofCodec(codec));
    }

    public Path directory() { return rootDir; }
    public long estimatedCachedCount() { return cache.estimatedSize(); }
    public void invalidate(String entryId) { cache.invalidate(normalizeId(entryId)); }
    public void invalidateAll() { cache.invalidateAll(); }
    @Override public String reloadName() { return name; }

    /** O(1) non-blocking reload: atomically invalidates cached entries so future accesses re-read fresh disk data. */
    @Override
    public Prepared prepareReload() {
        return cache::invalidateAll;
    }

    /** Loads or returns the cached entry for {@code entryId} with per-key single-flight stampede protection. */
    public @Nullable T get(String entryId) {
        String id = normalizeId(entryId);
        CachedSlot<T> slot = loadSlotSingleFlight(id);
        return slot != null ? slot.value() : null;
    }

    /** Fast-path O(1) return on warm cache hit; otherwise loads off-thread on {@code ioExecutor}. */
    public CompletableFuture<@Nullable T> getAsync(String entryId, Executor ioExecutor) {
        Objects.requireNonNull(ioExecutor, "ioExecutor");
        String id = normalizeId(entryId);
        if (!revalidateOnRead) {
            CachedSlot<T> existing = cache.getIfPresent(id);
            if (existing != null) return CompletableFuture.completedFuture(existing.value());
        }
        return CompletableFuture.supplyAsync(() -> {
            CachedSlot<T> slot = loadSlotSingleFlight(id);
            return slot != null ? slot.value() : null;
        }, ioExecutor);
    }

    private @Nullable CachedSlot<T> loadSlotSingleFlight(String id) {
        if (!revalidateOnRead) {
            return cache.get(id, key -> computeSlot(key, null));
        }
        return cache.asMap().compute(id, this::computeSlot);
    }

    private @Nullable CachedSlot<T> computeSlot(String id, @Nullable CachedSlot<T> existing) {
        ResolvedFile resolved = resolveExistingFile(id);
        if (resolved == null) return CachedSlot.absent();
        long mtime = resolved.attrs().lastModifiedTime().toMillis();
        long size = resolved.attrs().size();
        if (existing != null && existing.present() && interpolator.isCacheStable()
                && CompiledPackCache.isFreshFingerprint(existing.lastModifiedMillis(), existing.size(), mtime, size, System.currentTimeMillis())) {
            return existing;
        }
        return parseToSlot(id, resolved.path(), mtime, size);
    }

    private @Nullable CachedSlot<T> parseToSlot(String id, Path file, long mtime, long size) {
        String rel = normalizedRoot.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
        ConfigDiagnostics diag = new ConfigDiagnostics();
        YamlSection section = YamlLoader.loadFile(rel, file, new YamlLoadOptions(interpolator, trackSpans), diag);
        T parsed = (section.isEmpty() && diag.hasErrors()) ? null : parser.parse(id, section, diag);
        if (onDiagnostics != null && !diag.isEmpty()) onDiagnostics.accept(diag);
        if (diag.hasErrors()) {
            if (failOnError) diag.throwIfErrors(name + ":" + id);
            return null;
        }
        return new CachedSlot<>(true, mtime, size, parsed);
    }

    private @Nullable ResolvedFile resolveExistingFile(String id) {
        if (pathResolver != null) {
            return probeRegularFile(ensureContained(pathResolver.apply(id), id));
        }
        ResolvedFile yml = probeRegularFile(ensureContained(normalizedRoot.resolve(id + ".yml"), id));
        if (yml != null) return yml;
        return probeRegularFile(ensureContained(normalizedRoot.resolve(id + ".yaml"), id));
    }

    private static @Nullable ResolvedFile probeRegularFile(Path file) {
        BasicFileAttributes attrs = readAttrsOrNull(file);
        return (attrs != null && attrs.isRegularFile()) ? new ResolvedFile(file, attrs) : null;
    }

    private static final class SlotExpiry<T> implements Expiry<String, CachedSlot<T>> {
        private final long presentAccessNanos;
        SlotExpiry(long presentAccessNanos) { this.presentAccessNanos = presentAccessNanos; }
        @Override public long expireAfterCreate(String k, CachedSlot<T> v, long t) { return v.present() ? presentAccessNanos : ABSENT_TTL_NANOS; }
        @Override public long expireAfterUpdate(String k, CachedSlot<T> v, long t, long cur) { return v.present() ? presentAccessNanos : ABSENT_TTL_NANOS; }
        @Override public long expireAfterRead(String k, CachedSlot<T> v, long t, long cur) { return v.present() ? presentAccessNanos : cur; }
    }

    private Path ensureContained(Path candidate, String id) {
        Path norm = Objects.requireNonNull(candidate, "pathResolver returned null").toAbsolutePath().normalize();
        if (!norm.startsWith(normalizedRoot) || norm.equals(normalizedRoot)) {
            throw new IllegalArgumentException("Entry ID '" + id + "' escapes config directory " + normalizedRoot);
        }
        return norm;
    }

    private static String normalizeId(String entryId) {
        Objects.requireNonNull(entryId, "entryId");
        String trimmed = entryId.strip();
        if (trimmed.isEmpty() || trimmed.indexOf('\0') >= 0 || trimmed.indexOf('\\') >= 0 || trimmed.startsWith("/")) {
            throw new IllegalArgumentException("Invalid lazy config entry ID: '" + entryId + "'");
        }
        int start = 0, len = trimmed.length();
        while (start <= len) {
            int slash = trimmed.indexOf('/', start);
            String seg = slash < 0 ? trimmed.substring(start) : trimmed.substring(start, slash);
            if (seg.isEmpty() || seg.startsWith(".")) {
                throw new IllegalArgumentException("Invalid path segment in config entry ID: '" + entryId + "'");
            }
            if (slash < 0) break;
            start = slash + 1;
        }
        return trimmed;
    }

    private static @Nullable BasicFileAttributes readAttrsOrNull(Path file) {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class);
        } catch (IOException ex) {
            return null;
        }
    }

    public static final class Builder<T> {
        private final String name;
        private final Path directory;
        private final ConfigEntryParser<T> parser;
        private @Nullable Function<String, Path> pathResolver;
        private ConfigInterpolator interpolator = ConfigInterpolator.ENV;
        private long maxCachedEntries = DEFAULT_MAX_CACHED;
        private @Nullable Duration expireAfterAccess;
        private boolean trackSpans = true;
        private boolean revalidateOnRead;
        private boolean failOnError;
        private @Nullable Consumer<ConfigDiagnostics> onDiagnostics;

        private Builder(String name, Path directory, ConfigEntryParser<T> parser) {
            this.name = Objects.requireNonNull(name, "name");
            this.directory = Objects.requireNonNull(directory, "directory");
            this.parser = Objects.requireNonNull(parser, "parser");
        }

        /** Optional custom shard path resolver (e.g. {@code id -> dir.resolve(id.substring(0, 2)).resolve(id + ".yml")}). */
        public Builder<T> pathResolver(@Nullable Function<String, Path> resolver) { this.pathResolver = resolver; return this; }
        public Builder<T> interpolator(ConfigInterpolator interpolator) { this.interpolator = Objects.requireNonNull(interpolator, "interpolator"); return this; }
        public Builder<T> maxCachedEntries(long max) { this.maxCachedEntries = Math.max(1L, max); return this; }
        public Builder<T> expireAfterAccess(@Nullable Duration duration) { this.expireAfterAccess = duration; return this; }
        public Builder<T> trackSpans(boolean enabled) { this.trackSpans = enabled; return this; }
        public Builder<T> revalidateOnRead(boolean enabled) { this.revalidateOnRead = enabled; return this; }
        public Builder<T> failOnError(boolean enabled) { this.failOnError = enabled; return this; }
        public Builder<T> onDiagnostics(@Nullable Consumer<ConfigDiagnostics> listener) { this.onDiagnostics = listener; return this; }
        public LazyConfigDirectory<T> build() { return new LazyConfigDirectory<>(this); }
    }
}
