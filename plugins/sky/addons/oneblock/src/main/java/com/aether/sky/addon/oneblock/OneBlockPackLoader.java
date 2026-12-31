package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigDirectoryHandle;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Multi-pack directory loader scanning {@code packs/<id>/pack.yml}. Compiles all enabled packs'
 * {@code features/}, {@code games/}, {@code presets/}, {@code phases/}, and optional {@code spread.yml} atomically off-thread.
 */
final class OneBlockPackLoader implements Reloadable, Supplier<OneBlockPack> {

    static final String DEFAULT_PACK = "default";
    private static final String DEFAULT_ROOT = "packs/" + DEFAULT_PACK + "/";
    private static final Pattern NAMESPACE_PATTERN = Pattern.compile("[a-z][a-z0-9_]{0,47}");
    private static final Set<String> MANIFEST_KEYS = Set.of(
            "enabled", "namespace", "name", "version", "author", "description", "priority", "requires", "exports", "assets"
    );

    record PackManifest(
            String folderName,
            String namespace,
            String name,
            String version,
            String author,
            String description,
            boolean enabled,
            int priority, YamlSection root
    ) {}

    private final Path folder;
    private final Function<String, @Nullable InputStream> resource;
    private final @Nullable Executor io;
    private final Supplier<String> preset;
    private final Runnable changed;
    private volatile OneBlockPack active;

    OneBlockPackLoader(Path folder, Function<String, @Nullable InputStream> resource, @Nullable Executor io,
                       Supplier<String> preset, Runnable changed) {
        this.folder = folder;
        this.resource = resource;
        this.io = io;
        this.preset = preset;
        this.changed = changed;
        Path packsDir = folder.resolve("packs");
        if (!Files.exists(packsDir)) seedDefaultPack(packsDir);
        active = select(compile());
    }

    private OneBlockPack select(Map<String, OneBlockPack> compiled) {
        String id = preset.get();
        var rules = compiled.get(id);
        if (rules == null) throw new IllegalArgumentException("config.yml 未定义的预设 " + id);
        return rules;
    }

    static String[] defaults(String name, Function<String, @Nullable InputStream> resource) {
        String path = DEFAULT_ROOT + name + ".index";
        try (var stream = Objects.requireNonNull(resource.apply(path), path)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip).filter(line -> !line.isEmpty()).toArray(String[]::new);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    static Map<String, YamlSection> read(Path dir, String name, @Nullable Executor io) {
        var builder = ConfigDirectoryHandle.<YamlSection>builder("oneblock-" + name, dir, (id, root, diag) -> root)
                .syncMode(YamlSync.SyncMode.CREATE_ONLY).recursive(true).trackSpans(true).incrementalReload(false)
                .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.FAIL_FAST_ALL).ioExecutor(io);
        return builder.build().get();
    }

    private void seedDefaultPack(Path packsDir) {
        Path defDir = packsDir.resolve(DEFAULT_PACK);
        copyResource(DEFAULT_ROOT + "pack.yml", defDir.resolve("pack.yml"), true);
        copyResource(DEFAULT_ROOT + "spread.yml", defDir.resolve("spread.yml"), false);
        for (String rel : defaults("content", resource)) {
            copyResource(DEFAULT_ROOT + rel, defDir.resolve(rel), true);
        }
        for (String rel : defaults("phases", resource)) {
            copyResource(DEFAULT_ROOT + "phases/" + rel, defDir.resolve("phases").resolve(rel), true);
        }
    }

    private void copyResource(String resourcePath, Path target, boolean required) {
        try (InputStream in = resource.apply(resourcePath)) {
            if (in == null) {
                if (required) throw new IllegalStateException("Missing bundled OneBlock resource: " + resourcePath);
                return;
            }
            if (target.getParent() != null) Files.createDirectories(target.getParent());
            Files.copy(in, target);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed seeding " + resourcePath, ex);
        }
    }

    private Map<String, OneBlockPack> compile() {
        Path packsDir = folder.resolve("packs");
        ConfigDiagnostics diag = new ConfigDiagnostics();
        List<PackManifest> enabled = discoverEnabledPacks(packsDir, diag);
        diag.throwIfErrors("oneblock-packs");
        if (enabled.isEmpty()) throw new IllegalArgumentException("packs/ 至少需要一个已启用的内容包");

        var allContent = new OneBlockCatalog();
        for (PackManifest manifest : enabled) {
            loadPackParts(packsDir.resolve(manifest.folderName()), manifest, allContent, diag);
        }
        diag.throwIfErrors("oneblock-packs");
        return allContent.compile();
    }

    private List<PackManifest> discoverEnabledPacks(Path packsDir, ConfigDiagnostics diag) {
        if (!Files.isDirectory(packsDir)) {
            diag.error(SourceSpan.ofSource(packsDir.toString()), "", "Missing packs/ directory");
            return List.of();
        }
        List<Path> dirs = listPackDirectories(packsDir);
        List<PackManifest> enabled = new ArrayList<>(dirs.size());
        Set<String> seenNamespaces = new HashSet<>();
        for (Path dir : dirs) {
            PackManifest manifest = loadManifest(dir, diag);
            if (manifest == null || !manifest.enabled()) continue;
            if (!seenNamespaces.add(manifest.namespace())) {
                diag.error(SourceSpan.ofSource("packs/" + manifest.folderName() + "/pack.yml"), "namespace",
                        "Duplicate pack namespace: " + manifest.namespace());
                continue;
            }
            enabled.add(manifest);
        }
        enabled.sort(Comparator.comparingInt(PackManifest::priority).thenComparing(PackManifest::folderName));
        return enabled;
    }

    private static List<Path> listPackDirectories(Path packsDir) {
        List<Path> dirs = new ArrayList<>();
        try (var stream = Files.list(packsDir)) {
            stream.forEach(p -> {
                String name = p.getFileName().toString();
                if (!name.startsWith(".") && Files.isDirectory(p)) dirs.add(p);
            });
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed listing packs/", ex);
        }
        dirs.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return dirs;
    }

    static @Nullable PackManifest loadManifest(Path packDir, ConfigDiagnostics diag) {
        String folderName = packDir.getFileName().toString();
        Path manifestFile = packDir.resolve("pack.yml");
        if (!Files.isRegularFile(manifestFile)) {
            diag.error(SourceSpan.ofSource("packs/" + folderName), "", "Pack directory requires pack.yml: " + folderName);
            return null;
        }
        YamlSection root = YamlLoader.loadFile("packs/" + folderName + "/pack.yml", manifestFile, YamlLoadOptions.DEFAULT, diag);
        return decodeManifest(folderName, root, diag);
    }

    static @Nullable PackManifest decodeManifest(String folderName, YamlSection root, ConfigDiagnostics diag) {
        YamlNode.Mapping map = root.asNode();
        int before = diag.errors().size();
        OneBlockFxCodec.rejectUnknownKeys(map, MANIFEST_KEYS, diag);
        YamlFieldReader r = map.reader(diag);
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, true);
        String defaultNs = folderName.toLowerCase(Locale.ROOT);
        String ns = r.opt("namespace", YamlCodec.NON_BLANK_STRING, defaultNs);
        if (!NAMESPACE_PATTERN.matcher(ns).matches() || ns.contains("__")) {
            diag.error(map.span(), map.path() + ".namespace", "Invalid pack namespace: " + ns);
        }
        String name = r.opt("name", YamlCodec.NON_BLANK_STRING, folderName);
        String version = r.opt("version", YamlCodec.NON_BLANK_STRING, "1.0.0");
        String author = r.opt("author", YamlCodec.STRING, "");
        String desc = r.opt("description", YamlCodec.STRING, "");
        int priority = r.opt("priority", YamlCodec.intRange(-10_000, 10_000), 0);
        if (diag.errors().size() > before) return null;
        return new PackManifest(folderName, ns, name, version, author, desc, enabled, priority, root);
    }

    private void loadPackParts(
            Path packDir, PackManifest manifest, OneBlockCatalog allContent,
            ConfigDiagnostics diag
    ) {
        String ns = manifest.namespace();
        allContent.add(ns, "pack", manifest.root());
        for (String group : OneBlockCatalog.GROUPS) {
            var dir = packDir.resolve(group);
            if (!Files.isDirectory(dir)) continue;
            read(dir, group + "-" + ns, io).forEach((rel, sec) -> allContent.add(ns, group, sec));
        }
        Path lang = packDir.resolve("lang");
        if (Files.isDirectory(lang)) {
            read(lang, "lang-" + ns, io).forEach((file, messages) -> allContent.language(ns, file, messages));
        }
        Path phasesDir = packDir.resolve("phases");
        if (Files.isDirectory(phasesDir)) {
            read(phasesDir, "phases-" + manifest.folderName(), io).forEach((rel, sec) ->
                    allContent.add(ns, "phase", OneBlockCatalog.phase(ns, rel, sec)));
        }
        Path spreadFile = packDir.resolve("spread.yml");
        if (Files.isRegularFile(spreadFile)) {
            YamlSection raw = YamlLoader.loadFile(
                    "packs/" + manifest.folderName() + "/spread.yml", spreadFile, YamlLoadOptions.DEFAULT, diag);
            allContent.add(ns, "spread", raw);
        }
    }

    @Override public OneBlockPack get() { return active; }
    @Override public String reloadName() { return "oneblock-pack"; }
    @Override public StageId stage() { return StageId.of("oneblock_pack"); }
    @Override public Set<StageId> dependsOn() { return Set.of(StageId.CORE_CONFIG); }

    @Override public Prepared prepareReload() {
        var versions = compile();
        return new Prepared() {
            private @Nullable OneBlockPack next;

            @Override public void commit() { next = select(versions); }
            @Override public void rollback() { next = null; }
            @Override public void afterCommit() {
                active = Objects.requireNonNull(next);
                changed.run();
            }
        };
    }
}
