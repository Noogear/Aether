package com.aether.sky.app.storage;

import com.aether.core.db.SqlSession;
import com.aether.core.io.AtomicFiles;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Transactional relational archives, restored only during startup before publishing the island index. */
public final class SkyArchive {
    private final SkySchema schema;
    private final Path directory;

    public SkyArchive(SkySchema schema, Path root) {
        this.schema = schema;
        directory = root.resolve("backups");
    }

    public String capture(SqlSession session) {
        String name = UUID.randomUUID() + ".sky.gz";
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

    public void restoreRequested(SqlSession session) {
        Path request = directory.resolve("restore.request");
        if (!Files.isRegularFile(request)) return;
        try {
            if (Files.size(request) > 96) throw new IOException("Invalid restore request");
            String name = Files.readString(request).strip();
            if (!name.matches("[a-f0-9-]{36}\\.sky\\.gz")) throw new IOException("Invalid archive name");
            Path path = directory.resolve(name);
            if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing archive");
            String last = session.queryOne("SELECT meta_value FROM " + schema.system + " WHERE meta_key='restored'",
                    SqlSession.ParamBinder.NONE, row -> row.getString(1));
            if (name.equals(last)) return;
            String safety = capture(session);
            Files.writeString(directory.resolve("before-restore.txt"), safety, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try (var input = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
                session.restoreTables(schema.archiveTables(), input);
            }
            session.execute("DELETE FROM " + schema.system + " WHERE meta_key='restored'");
            session.update("INSERT INTO " + schema.system + "(meta_key,meta_value) VALUES('restored',?)", p -> p.setString(1, name));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public void clearRequest() {
        AtomicFiles.deleteQuietly(directory.resolve("restore.request"));
    }
}
