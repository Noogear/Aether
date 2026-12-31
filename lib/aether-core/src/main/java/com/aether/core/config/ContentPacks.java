package com.aether.core.config;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Discovery and dependency checks shared by on-disk packs and restored configuration snapshots. */
public final class ContentPacks {
    private static final Pattern NAMESPACE = Pattern.compile("[a-z][a-z0-9_]{0,47}");
    private static final YamlCodec<List<String>> REQUIRES = YamlCodec.listOf(YamlCodec.NON_BLANK_STRING);
    private static final int MAX_DEPTH = 32;

    /** Enabled pack and its complete manifest, including the caller's extension fields. */
    public record Manifest(Path directory, String namespace, int priority, YamlSection root) {}

    private record Closure(Set<String> names, int depth) {}
    private final Map<String, YamlSection> manifests = new TreeMap<>();
    private final Map<String, Set<String>> direct = new HashMap<>();
    private final Map<String, Closure> closures = new HashMap<>();

    public void add(String namespace, YamlSection root) {
        if (!validNamespace(namespace)) throw new IllegalArgumentException("Invalid pack namespace: " + namespace);
        var requires = root.asNode().child("requires");
        Set<String> parents = requires == null ? Set.of() : new TreeSet<>(REQUIRES.decodeOrThrow(requires));
        if (manifests.putIfAbsent(namespace, root) != null) {
            throw new IllegalArgumentException(root.spanOf("namespace").format() + " Duplicate pack " + namespace);
        }
        direct.put(namespace, parents);
    }

    private static boolean validNamespace(String name) {
        return NAMESPACE.matcher(name).matches() && !name.contains("__");
    }

    public Set<String> namespaces() { return Collections.unmodifiableSet(manifests.keySet()); }

    public YamlSection manifest(String namespace) {
        var root = manifests.get(namespace);
        if (root == null) throw new IllegalArgumentException("依赖包未加载 " + namespace);
        return root;
    }

    /** Cross-pack references require direct authorization, independent of the loading closure. */
    public boolean requires(String namespace, String dependency) {
        return direct.getOrDefault(namespace, Set.of()).contains(dependency);
    }

    /** Includes the pack itself, in namespace order. */
    public Set<String> closure(String namespace) {
        var cached = closures.get(namespace);
        return cached == null ? resolve(namespace, new HashSet<>()).names : cached.names;
    }

    private Closure resolve(String namespace, Set<String> stack) {
        var cached = closures.get(namespace);
        if (cached != null) return cached;
        var root = manifest(namespace);
        if (!stack.add(namespace) || stack.size() > MAX_DEPTH) throw invalidGraph(root, namespace);
        var result = new TreeSet<String>();
        result.add(namespace);
        int depth = 1;
        for (String parent : direct.get(namespace)) {
            Closure closure = resolve(parent, stack);
            result.addAll(closure.names);
            depth = Math.max(depth, closure.depth + 1);
        }
        if (depth > MAX_DEPTH) throw invalidGraph(root, namespace);
        stack.remove(namespace);
        var closure = new Closure(Collections.unmodifiableSet(result), depth);
        closures.put(namespace, closure);
        return closure;
    }

    private static IllegalArgumentException invalidGraph(YamlSection root, String namespace) {
        return new IllegalArgumentException(root.spanOf("requires").format() + " requires 依赖成环或过深 " + namespace);
    }

    /** Reads all manifests before returning enabled packs ordered by priority, then directory name. */
    public static List<Manifest> discover(Path packs, Set<String> extraKeys) {
        var diag = new ConfigDiagnostics();
        var enabled = new ArrayList<Manifest>();
        var seen = new HashSet<String>();
        try (var stream = Files.list(packs)) {
            var directories = stream.filter(p -> !p.getFileName().toString().startsWith("."))
                    .filter(Files::isDirectory).sorted(Comparator.comparing(Path::toString)).toList();
            for (Path dir : directories) {
                var pack = load(dir, extraKeys, diag);
                if (pack == null) continue;
                if (seen.add(pack.namespace)) enabled.add(pack);
                else diag.error(pack.root.spanOf("namespace"), "namespace", "Duplicate pack namespace: " + pack.namespace);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed listing " + packs, ex);
        }
        diag.throwIfErrors(packs.toString());
        enabled.sort(Comparator.comparingInt(Manifest::priority).thenComparing(m -> m.directory.getFileName().toString()));
        return List.copyOf(enabled);
    }

    private static @Nullable Manifest load(Path dir, Set<String> extraKeys, ConfigDiagnostics diag) {
        String folder = dir.getFileName().toString();
        Path file = dir.resolve("pack.yml");
        if (!Files.isRegularFile(file)) {
            diag.error(SourceSpan.ofSource(file.toString()), "", "Pack directory requires pack.yml: " + folder);
            return null;
        }
        var root = YamlLoader.loadFile("packs/" + folder + "/pack.yml", file, YamlLoadOptions.DEFAULT, diag);
        var map = root.asNode();
        var r = map.reader(diag);
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, true);
        String ns = r.opt("namespace", YamlCodec.NON_BLANK_STRING, folder.toLowerCase(Locale.ROOT));
        if (!validNamespace(ns)) {
            diag.error(map.spanOf("namespace"), "namespace", "Invalid pack namespace: " + ns);
        }
        r.optNullable("name", YamlCodec.NON_BLANK_STRING);
        r.optNullable("version", YamlCodec.NON_BLANK_STRING);
        r.optNullable("author", YamlCodec.STRING);
        r.optNullable("description", YamlCodec.STRING);
        int priority = r.opt("priority", YamlCodec.intRange(-10_000, 10_000), 0);
        // Dependencies and plugin-specific export declarations are decoded during assembly.
        r.allow("requires", "exports");
        r.allowAll(extraKeys);
        r.rejectUnknownKeys();
        return enabled ? new Manifest(dir, ns, priority, root) : null;
    }

    public static Map<String, YamlSection> read(Path dir, String name, @Nullable Executor io) {
        return ConfigDirectoryHandle.<YamlSection>builder(name, dir, (id, root, diag) -> root)
                .syncMode(YamlSync.SyncMode.CREATE_ONLY).recursive(true).trackSpans(true).incrementalReload(false)
                .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.FAIL_FAST_ALL).ioExecutor(io).build().get();
    }

    public static List<String> index(String path, Function<String, @Nullable InputStream> resource) {
        try (var input = Objects.requireNonNull(resource.apply(path), path)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip).filter(line -> !line.isEmpty()).toList();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /**
     * Installs a bundled pack only when the entire packs directory is absent. Each index file
     * maps to a relative base directory. A failed copy never publishes a partial installation.
     */
    public static void seed(Path packs, String pack, Function<String, @Nullable InputStream> resource,
                            Map<String, String> indexes, List<String> optional) {
        if (Files.exists(packs)) return;
        if (!validNamespace(pack)) throw new IllegalArgumentException("Invalid pack " + pack);
        String prefix = "packs/" + pack + "/";
        try {
            Path parent = Files.createDirectories(packs.toAbsolutePath().getParent());
            Path staged = Files.createTempDirectory(parent, ".packs-");
            try {
                Path root = staged.resolve(pack);
                copy(root, prefix, "pack.yml", resource, true);
                for (String name : optional) copy(root, prefix, name, resource, false);
                for (var entry : indexes.entrySet()) {
                    for (String name : index(prefix + entry.getKey(), resource)) {
                        String base = entry.getValue();
                        copy(root, prefix, base.isEmpty() ? name : base + "/" + name, resource, true);
                    }
                }
                Files.move(staged, packs);
            } catch (IOException | RuntimeException failure) {
                try (var paths = Files.walk(staged)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed seeding " + packs, ex);
        }
    }

    private static void copy(Path root, String prefix, String relative, Function<String, @Nullable InputStream> resource,
                             boolean required) throws IOException {
        Path path = Path.of(relative);
        if (path.isAbsolute() || path.normalize().startsWith("..")) throw new IllegalArgumentException("Invalid pack path " + relative);
        Path file = root.resolve(path).normalize();
        if (!file.startsWith(root) || file.equals(root)) throw new IllegalArgumentException("Invalid pack path " + relative);
        try (var input = resource.apply(prefix + relative)) {
            if (input == null) {
                if (required) throw new IllegalStateException("Missing bundled resource: " + prefix + relative);
                return;
            }
            Files.createDirectories(file.getParent());
            Files.copy(input, file);
        }
    }
}
