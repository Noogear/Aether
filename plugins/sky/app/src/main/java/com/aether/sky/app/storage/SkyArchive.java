package com.aether.sky.app.storage;

import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import com.aether.sky.app.island.PermissionTemplate;
import org.jspecify.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Relational archives with UTC timestamps, retention pruning, and nonce-verified startup restore. */
public final class SkyArchive {
    // All file mutations share the single-permit archive executor, including post-commit cleanup.
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private final SkySchema schema;
    private final BackgroundIoExecutor io;
    private final Path directory;
    private final com.aether.engine.runtime.KeyedCoalescer.SingleFlight<String> captures =
            new com.aether.engine.runtime.KeyedCoalescer.SingleFlight<>();
    private volatile long lastCapture = System.nanoTime();
    private volatile List<String> names = List.of();

    public SkyArchive(SkySchema schema, Path root, BackgroundIoExecutor io) {
        this.io = io;
        this.schema = schema;
        directory = root.resolve("backups");
        names = list();
    }

    public boolean busy() { return captures.busy("archive"); }

    public boolean due(int minutes) {
        return minutes > 0 && System.nanoTime() - lastCapture >= java.util.concurrent.TimeUnit.MINUTES.toNanos(minutes);
    }

    public CompletableFuture<String> captureAsync(int retainCount, java.util.function.Supplier<CompletableFuture<?>> flush) {
        return captures.run("archive", () -> flush.get().thenCompose(ignored ->
                io.supply(() -> schema.db.readSnapshot(s -> capture(s, retainCount))))
                .thenApply(file -> {
                    lastCapture = System.nanoTime();
                    return file;
                }));
    }

    public CompletableFuture<List<String>> listAsync() {
        return io.supply(this::list);
    }

    public CompletableFuture<Void> requestRestoreAsync(String fileName) {
        return io.run(() -> requestRestore(fileName));
    }

    String capture(SqlSession session, int retainCount) {
        String name = writeArchive(session);
        if (Files.notExists(directory.resolve("restore.request"))) prune(retainCount, name, name);
        return name;
    }

    private String writeArchive(SqlSession session) {
        String name = "sky-backup-" + FILE_TS.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 8) + ".sky.gz";
        try {
            Files.createDirectories(directory);
            Path stage = Files.createTempFile(directory, "sky-", ".part");
            try {
                try (var out = new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(stage)))) {
                    session.exportTables(schema.archiveTables(), out);
                }
                AtomicFiles.commitStaged(stage, directory.resolve(name));
            } finally {
                AtomicFiles.deleteQuietly(stage);
            }
            return name;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public List<String> suggestions() { return names; }

    List<String> list() {
        if (!Files.isDirectory(directory)) return List.of();
        try (var stream = Files.list(directory)) {
            names = stream.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> p.getFileName().toString())
                    .filter(SkyArchive::validName)
                    .sorted(Comparator.reverseOrder())
                    .toList();
            return names;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private void requestRestore(String fileName) {
        if (!validName(fileName)) throw new IllegalArgumentException("Invalid archive name: " + fileName);
        Path target = directory.resolve(fileName);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Archive not found: " + fileName);
        try {
            Files.createDirectories(directory);
            String payload = fileName + "|" + UUID.randomUUID();
            AtomicFiles.writeAtomic(directory.resolve("restore.request"), payload.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public @Nullable String restoreRequested(SqlSession session) {
        Path request = directory.resolve("restore.request");
        if (Files.notExists(request)) return null;
        try {
            if (Files.size(request) > 160) throw new IOException("Invalid restore request");
            String raw = Files.readString(request, StandardCharsets.UTF_8).strip();
            String[] parts = raw.split("\\|", 2);
            String name = parts[0];
            if (parts.length != 2 || !validName(name)
                    || !parts[1].matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                throw new IOException("Invalid restore request");
            }
            Path path = directory.resolve(name);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing archive");
            String last = session.queryOne("SELECT meta_value FROM " + schema.system + " WHERE meta_key='restored'",
                    SqlSession.ParamBinder.NONE, row -> row.getString(1));
            if (raw.equals(last)) return raw;
            String safety = writeArchive(session);
            AtomicFiles.writeAtomic(directory.resolve("before-restore.txt"), safety.getBytes(StandardCharsets.UTF_8));
            try (var input = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
                session.restoreTables(schema.archiveTables(), input);
            }
            verifyRestoredTemplates(session);
            session.execute("DELETE FROM " + schema.system + " WHERE meta_key='restored'");
            session.update("INSERT INTO " + schema.system + "(meta_key,meta_value) VALUES('restored',?)", p -> p.setString(1, raw));
            return raw;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private record Restored(String owner, Map<String, PermissionTemplate> templates, Set<String> worlds) {}

    // Inactive profiles and retired islands will not pass through the startup directory.
    private void verifyRestoredTemplates(SqlSession s) {
        String after = "";
        while (true) {
            var page = new LinkedHashMap<String, Restored>();
            String cursor = after;
            s.forEachRow("SELECT id,owner_uuid,templates_blob FROM " + schema.islandsWithTemplates()
                    + " WHERE id>? ORDER BY id LIMIT ?", p -> p.setString(1, cursor).setInt(2, SkySchema.ISLAND_BATCH), r -> {
                var bytes = r.getBytes(3);
                if (bytes == null) throw new IllegalStateException("Missing templates for " + r.getString(1));
                page.put(r.getString(1), new Restored(r.getString(2), IslandTemplateCodec.decode(bytes), new HashSet<>()));
            });
            if (page.isEmpty()) return;
            String last = page.lastEntry().getKey();
            SqlSession.ParamBinder range = p -> p.setString(1, cursor).setString(2, last);
            String filter = " WHERE island_id>? AND island_id<=?";
            s.forEachRow("SELECT island_id,world_key FROM " + schema.worldAccess + filter, range,
                    r -> page.get(r.getString(1)).worlds.add(r.getString(2)));
            for (var data : page.values()) PermissionTemplate.validateAll(data.templates, data.worlds);
            for (var table : List.of(schema.members, schema.coops)) {
                s.forEachRow("SELECT island_id,player_uuid,template_id FROM " + table + filter, range, r -> {
                    var data = page.get(r.getString(1));
                    boolean owner = table.equals(schema.members) && data.owner.equals(r.getString(2));
                    String template = r.getString(3);
                    if (owner ? !"owner".equals(template) : !data.templates.containsKey(template)) {
                        throw new IllegalStateException("Invalid template reference for " + r.getString(1));
                    }
                });
            }
            if (page.size() < SkySchema.ISLAND_BATCH) return;
            after = last;
        }
    }

    /** Acknowledges only the request whose database transaction has committed. */
    public void completeRestore(@Nullable String token, int retainCount) {
        if (token == null) return;
        Path request = directory.resolve("restore.request");
        try {
            if (!Files.readString(request).strip().equals(token)) return;
            String target = token.split("\\|", 2)[0];
            String safety = Files.readString(directory.resolve("before-restore.txt")).strip();
            Files.delete(request);
            prune(retainCount, target, safety);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private void prune(int retainCount, String target, String safety) {
        int remaining = retainCount - (target.equals(safety) ? 1 : 2);
        for (String name : list()) {
            if (name.equals(target) || name.equals(safety)) continue;
            if (--remaining < 0) AtomicFiles.deleteQuietly(directory.resolve(name));
        }
        names = list();
    }

    private static boolean validName(String name) {
        return name.matches("sky-backup-[0-9]{8}-[0-9]{6}-[a-f0-9]{8}\\.sky\\.gz");
    }
}
