package com.aether.sky.app.storage;

import com.aether.core.db.SqlSession;
import com.aether.core.io.AtomicFiles;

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
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private final SkySchema schema;
    private final Path directory;

    public SkyArchive(SkySchema schema, Path root) {
        this.schema = schema;
        directory = root.resolve("backups");
    }

    public String capture(SqlSession session, int retainCount) {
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
            prune(Math.max(1, retainCount));
            return name;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public List<String> list() {
        if (!Files.isDirectory(directory)) return List.of();
        try (var stream = Files.list(directory)) {
            return stream.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> p.getFileName().toString())
                    .filter(SkyArchive::validName)
                    .sorted(Comparator.reverseOrder())
                    .toList();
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

    public void restoreRequested(SqlSession session, int retainCount) {
        Path request = directory.resolve("restore.request");
        if (!Files.isRegularFile(request)) return;
        try {
            if (Files.size(request) > 160) throw new IOException("Invalid restore request");
            String raw = Files.readString(request, StandardCharsets.UTF_8).strip();
            String[] parts = raw.split("\\|", 2);
            String name = parts[0];
            String token = parts.length == 2 ? raw : name;
            if (!validName(name)) throw new IOException("Invalid archive name");
            Path path = directory.resolve(name);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing archive");
            String last = session.queryOne("SELECT meta_value FROM " + schema.system + " WHERE meta_key='restored'",
                    SqlSession.ParamBinder.NONE, row -> row.getString(1));
            if (token.equals(last)) return;
            String safety = capture(session, retainCount);
            AtomicFiles.writeAtomic(directory.resolve("before-restore.txt"), safety.getBytes(StandardCharsets.UTF_8));
            try (var input = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
                session.restoreTables(schema.archiveTables(), input);
            }
            session.execute("DELETE FROM " + schema.system + " WHERE meta_key='restored'");
            session.update("INSERT INTO " + schema.system + "(meta_key,meta_value) VALUES('restored',?)", p -> p.setString(1, token));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public void clearRequest() {
        AtomicFiles.deleteQuietly(directory.resolve("restore.request"));
    }

    private void prune(int retainCount) {
        List<String> files = list();
        for (int i = retainCount; i < files.size(); i++) {
            AtomicFiles.deleteQuietly(directory.resolve(files.get(i)));
        }
    }

    public static boolean validName(String name) {
        return name.matches("sky-backup-[0-9]{8}-[0-9]{6}-[a-f0-9]{8}\\.sky\\.gz")
                || name.matches("[a-f0-9-]{36}\\.sky\\.gz");
    }
}
