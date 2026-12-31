package com.aether.core.config;

import com.aether.core.io.AtomicFiles;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.representer.Representer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Non-destructive, comment-preserving YAML default synchronizer built directly on SnakeYAML 2.2's
 * native AST ({@link Yaml#compose} / {@link Yaml#serialize} with {@code processComments=true}).
 * Never overwrites existing user values or comments, creates rotating {@code .backups/} snapshots
 * prior to mutation, and writes atomically via temp-file rename.
 */
public final class YamlSync {

    public static final int DEFAULT_MAX_BACKUPS = 5;
    private static final DateTimeFormatter BACKUP_TS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    /** Synchronization mode governing default file creation and missing-key merging. */
    public enum SyncMode {
        /** Copy default template only when the target file does not yet exist. */
        CREATE_ONLY,
        /** Create if missing, or non-destructively append missing default keys (with comments) after backup. */
        MERGE_MISSING,
        /** Never create or modify files on disk. */
        NONE
    }

    /** Immutable outcome of synchronizing a YAML file against its bundled default template. */
    public static final class SyncResult {
        public static final SyncResult UNCHANGED = trusted(false, List.of(), null);

        private final boolean created;
        private final List<String> addedPaths;
        private final @Nullable Path backupFile;

        public SyncResult(boolean created, List<String> addedPaths, @Nullable Path backupFile) {
            this(true, created, List.copyOf(Objects.requireNonNull(addedPaths, "addedPaths")), backupFile);
        }

        private SyncResult(boolean trusted, boolean created, List<String> addedPaths, @Nullable Path backupFile) {
            this.created = created;
            this.addedPaths = addedPaths;
            this.backupFile = backupFile;
        }

        static SyncResult trusted(boolean created, List<String> immutableAddedPaths, @Nullable Path backupFile) {
            return new SyncResult(true, created, immutableAddedPaths, backupFile);
        }

        public boolean created() { return created; }
        public List<String> addedPaths() { return addedPaths; }
        public @Nullable Path backupFile() { return backupFile; }

        public boolean modified() {
            return created || !addedPaths.isEmpty();
        }

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof SyncResult other
                    && created == other.created
                    && addedPaths.equals(other.addedPaths)
                    && Objects.equals(backupFile, other.backupFile);
        }

        @Override
        public int hashCode() { return Objects.hash(created, addedPaths, backupFile); }

        @Override
        public String toString() {
            return "SyncResult[created=" + created + ", addedPaths=" + addedPaths + ", backupFile=" + backupFile + "]";
        }
    }

    record MergeOutput(String mergedYaml, List<String> addedPaths) {}

    private YamlSync() {}

    /** Synchronizes {@code target} against {@code defaultSupplier} according to {@code mode}. */
    public static SyncResult syncFile(
            Path target,
            @Nullable Supplier<@Nullable InputStream> defaultSupplier,
            SyncMode mode,
            int maxBackups
    ) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(mode, "mode");
        if (mode == SyncMode.NONE || defaultSupplier == null) {
            return SyncResult.UNCHANGED;
        }
        if (!Files.exists(target)) {
            return writeInitialDefault(target, defaultSupplier);
        }
        if (mode == SyncMode.CREATE_ONLY) {
            return SyncResult.UNCHANGED;
        }
        return mergeIntoExistingFile(target, defaultSupplier, requirePositiveBackups(maxBackups));
    }

    private static int requirePositiveBackups(int maxBackups) {
        if (maxBackups < 1) {
            throw new IllegalArgumentException("maxBackups must be >= 1: " + maxBackups);
        }
        return maxBackups;
    }

    /** Pure in-memory comment-preserving missing-key merge (never touches disk). */
    static MergeOutput mergeText(String userYaml, String defaultYaml) {
        if (defaultYaml.isBlank()) {
            return new MergeOutput(userYaml, List.of());
        }
        Yaml yaml = newCommentAwareYaml();
        Node userNode;
        try {
            userNode = yaml.compose(new StringReader(userYaml));
        } catch (YAMLException ex) {
            return new MergeOutput(userYaml, List.of());
        }
        Node defaultNode;
        try {
            defaultNode = yaml.compose(new StringReader(defaultYaml));
        } catch (YAMLException ex) {
            throw new IllegalStateException("Invalid bundled default YAML", ex);
        }
        if (!(defaultNode instanceof MappingNode defaultMap)) {
            return new MergeOutput(userYaml, List.of());
        }
        if (userNode == null && userYaml.isBlank()) {
            List<String> allAdded = collectTopPaths(defaultMap);
            return new MergeOutput(defaultYaml, allAdded.isEmpty() ? List.of() : Collections.unmodifiableList(allAdded));
        }
        if (!(userNode instanceof MappingNode userMap)) {
            return new MergeOutput(userYaml, List.of());
        }
        List<String> added = new ArrayList<>();
        mergeMissing("", userMap, defaultMap, added);
        if (added.isEmpty()) {
            return new MergeOutput(userYaml, List.of());
        }
        StringWriter writer = new StringWriter(userYaml.length() + defaultYaml.length());
        yaml.serialize(userMap, writer);
        return new MergeOutput(writer.toString(), Collections.unmodifiableList(added));
    }

    private static SyncResult writeInitialDefault(Path target, Supplier<@Nullable InputStream> defaultSupplier) {
        byte[] bytes = readDefaultBytes(defaultSupplier);
        if (bytes == null) {
            return SyncResult.UNCHANGED;
        }
        AtomicFiles.writeAtomicUnchecked(target, bytes);
        return SyncResult.trusted(true, List.of(), null);
    }

    private static SyncResult mergeIntoExistingFile(
            Path target, Supplier<@Nullable InputStream> defaultSupplier, int maxBackups
    ) {
        byte[] defaultBytes = readDefaultBytes(defaultSupplier);
        if (defaultBytes == null || defaultBytes.length == 0) {
            return SyncResult.UNCHANGED;
        }
        String userText;
        try {
            userText = Files.readString(target, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading YAML file for sync: " + target, ex);
        }
        String defaultText = new String(defaultBytes, StandardCharsets.UTF_8);
        MergeOutput output = mergeText(userText, defaultText);
        if (output.addedPaths().isEmpty()) {
            return SyncResult.UNCHANGED;
        }
        Path backup = createBackup(target, maxBackups);
        AtomicFiles.writeAtomicUnchecked(target, output.mergedYaml().getBytes(StandardCharsets.UTF_8));
        return SyncResult.trusted(false, output.addedPaths(), backup);
    }

    private static void mergeMissing(String prefix, MappingNode userMap, MappingNode defaultMap, List<String> added) {
        List<NodeTuple> userTuples = userMap.getValue();
        Map<String, NodeTuple> byKey = new LinkedHashMap<>(userTuples.size());
        for (int i = 0, n = userTuples.size(); i < n; i++) {
            NodeTuple tuple = userTuples.get(i);
            if (tuple.getKeyNode() instanceof ScalarNode key) {
                byKey.putIfAbsent(key.getValue(), tuple);
            }
        }
        List<NodeTuple> defaultTuples = defaultMap.getValue();
        for (int i = 0, n = defaultTuples.size(); i < n; i++) {
            NodeTuple defTuple = defaultTuples.get(i);
            if (!(defTuple.getKeyNode() instanceof ScalarNode defKey)) continue;
            String key = defKey.getValue();
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            NodeTuple existing = byKey.get(key);
            if (existing == null) {
                userTuples.add(defTuple);
                added.add(path);
            } else if (existing.getValueNode() instanceof MappingNode existingChild
                    && defTuple.getValueNode() instanceof MappingNode defChild) {
                mergeMissing(path, existingChild, defChild, added);
            }
        }
    }

    private static List<String> collectTopPaths(MappingNode map) {
        List<String> paths = new ArrayList<>();
        for (NodeTuple tuple : map.getValue()) {
            if (tuple.getKeyNode() instanceof ScalarNode key) {
                paths.add(key.getValue());
            }
        }
        return paths;
    }

    private static Path createBackup(Path target, int maxBackups) {
        Path parent = target.getParent();
        Path backupDir = parent != null ? parent.resolve(".backups") : Path.of(".backups");
        String fileName = target.getFileName().toString();
        String baseTs = BACKUP_TS.format(Instant.now());
        try {
            Files.createDirectories(backupDir);
            Path backupFile = copyUniqueBackup(target, backupDir, fileName, baseTs);
            pruneOldBackups(backupDir, fileName + ".", maxBackups);
            return backupFile;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed creating config backup in: " + backupDir, ex);
        }
    }

    private static Path copyUniqueBackup(Path target, Path backupDir, String fileName, String baseTs) throws IOException {
        int attempt = 0;
        while (attempt < 100) {
            String suffix = attempt == 0 ? baseTs : baseTs + "-" + attempt;
            Path candidate = backupDir.resolve(fileName + "." + suffix + ".bak");
            try {
                Files.copy(target, candidate);
                return candidate;
            } catch (FileAlreadyExistsException collision) {
                attempt++;
            }
        }
        Path fallback = backupDir.resolve(fileName + "." + baseTs + "-" + System.nanoTime() + ".bak");
        Files.copy(target, fallback, StandardCopyOption.REPLACE_EXISTING);
        return fallback;
    }

    private static void pruneOldBackups(Path backupDir, String prefix, int keep) throws IOException {
        List<Path> matches;
        try (Stream<Path> files = Files.list(backupDir)) {
            matches = files.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(prefix) && n.endsWith(".bak");
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        }
        for (int i = 0, excess = matches.size() - keep; i < excess; i++) Files.deleteIfExists(matches.get(i));
    }

    private static byte @Nullable [] readDefaultBytes(Supplier<@Nullable InputStream> defaultSupplier) {
        try (InputStream stream = defaultSupplier.get()) {
            return stream == null ? null : stream.readAllBytes();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading default YAML resource", ex);
        }
    }

    /** Serializes resolved YAML data for a durable configuration snapshot without editing its source. */
    public static String snapshot(YamlSection section) {
        Objects.requireNonNull(section, "section");
        var options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setSplitLines(false);
        var loader = YamlLoader.newHardenedLoaderOptions();
        var yaml = new Yaml(new SafeConstructor(loader), new Representer(options), options, loader);
        return yaml.dump(section.withEntries(section.rawMap()).rawMap());
    }

    /** Compresses a UTF-8 snapshot as a single zlib stream, bounding the uncompressed size. */
    public static byte[] compressedSnapshot(YamlSection section, int maxBytes) {
        if (maxBytes < 1) throw new IllegalArgumentException("Invalid snapshot limit");
        byte[] yaml = snapshot(section).getBytes(StandardCharsets.UTF_8);
        if (yaml.length > maxBytes) throw new IllegalArgumentException("YAML snapshot exceeds " + maxBytes + " bytes");
        var buffer = new ByteArrayOutputStream();
        try (var stream = new DeflaterOutputStream(buffer)) {
            stream.write(yaml);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return buffer.toByteArray();
    }

    /** Decodes exactly one bounded zlib stream after an optional caller-owned prefix. */
    public static YamlSection restoreSnapshot(byte[] data, int offset, int maxBytes) {
        Objects.checkFromToIndex(offset, data.length, data.length);
        if (maxBytes < 1) throw new IllegalArgumentException("Invalid snapshot limit");
        var input = new ByteArrayInputStream(data, offset, data.length - offset);
        try (var inflater = new Inflater(); var stream = new InflaterInputStream(input, inflater)) {
            byte[] yaml = stream.readNBytes(maxBytes);
            if (stream.read() != -1) throw new IllegalStateException("YAML snapshot exceeds " + maxBytes + " bytes");
            if (!inflater.finished() || inflater.getRemaining() != 0 || input.available() != 0) {
                throw new IllegalStateException("Malformed YAML snapshot");
            }
            return YamlLoader.parseString(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(yaml)).toString());
        } catch (IOException ex) {
            throw new UncheckedIOException("Invalid compressed YAML snapshot", ex);
        }
    }

    private static Yaml newCommentAwareYaml() {
        LoaderOptions loader = YamlLoader.newHardenedLoaderOptions();
        loader.setProcessComments(true);
        DumperOptions dumper = new DumperOptions();
        dumper.setProcessComments(true);
        dumper.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumper.setIndent(2);
        dumper.setWidth(250);
        dumper.setSplitLines(false);
        dumper.setAllowUnicode(true);
        return new Yaml(new SafeConstructor(loader), new Representer(dumper), dumper, loader);
    }
}
