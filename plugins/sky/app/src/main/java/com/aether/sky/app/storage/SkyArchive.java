package com.aether.sky.app.storage;

import com.aether.core.db.SqlSession;
import com.aether.core.io.AtomicFiles;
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
import java.util.List;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Relational archives with UTC timestamps, retention pruning, and nonce-verified startup restore. */
public final class SkyArchive {
    // All file mutations share the single-permit archive executor, including post-commit cleanup.
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private final SkySchema schema;
    private final Path directory;
    private volatile List<String> names = List.of();

    public SkyArchive(SkySchema schema, Path root) {
        this.schema = schema;
        directory = root.resolve("backups");
        names = list();
    }

    public String capture(SqlSession session, int retainCount) {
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

    public List<String> list() {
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

    public void requestRestore(String fileName) {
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
            session.execute("DELETE FROM " + schema.system + " WHERE meta_key='restored'");
            session.update("INSERT INTO " + schema.system + "(meta_key,meta_value) VALUES('restored',?)", p -> p.setString(1, raw));
            return raw;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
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
