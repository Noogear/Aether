package com.aether.sky.addon.oneblock.pack;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ContentPacks.Manifest;
import com.aether.core.config.ContentPacks;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Multi-pack directory loader scanning {@code packs/<id>/pack.yml}. Compiles all enabled packs'
 * {@code features/}, {@code games/}, {@code presets/}, {@code phases/}, and optional {@code spread.yml} atomically off-thread.
 */
public final class OneBlockPackLoader implements Reloadable, Supplier<OneBlockPack> {

    private final Path packs;
    private final @Nullable Executor io;
    private final Supplier<String> preset;
    private final Runnable changed;
    private volatile OneBlockPack active;

    public OneBlockPackLoader(Path folder, Function<String, @Nullable InputStream> resource, @Nullable Executor io,
                       Supplier<String> preset, Runnable changed) {
        packs = folder.resolve("packs");
        this.io = io;
        this.preset = preset;
        this.changed = changed;
        ContentPacks.seed(packs, "default", resource, Map.of("content.index", "", "phases.index", "phases"), List.of("spread.yml"));
        active = select(compile());
    }

    private OneBlockPack select(Map<String, OneBlockPack> compiled) {
        String id = preset.get();
        var rules = compiled.get(id);
        if (rules == null) throw new IllegalArgumentException("config.yml 未定义的预设 " + id);
        return rules;
    }

    private Map<String, OneBlockPack> compile() {
        var diag = new ConfigDiagnostics();
        var enabled = ContentPacks.discover(packs, Set.of("assets"));
        if (enabled.isEmpty()) throw new IllegalArgumentException("packs/ 至少需要一个已启用的内容包");

        var allContent = new OneBlockCatalog();
        for (Manifest manifest : enabled) loadPackParts(manifest, allContent, diag);
        diag.throwIfErrors("oneblock-packs");
        return allContent.compile();
    }

    private void loadPackParts(Manifest manifest, OneBlockCatalog allContent, ConfigDiagnostics diag) {
        Path packDir = manifest.directory();
        String ns = manifest.namespace();
        allContent.add(ns, "pack", manifest.root());
        for (String group : OneBlockCatalog.GROUPS) {
            var dir = packDir.resolve(group);
            if (!Files.isDirectory(dir)) continue;
            ContentPacks.read(dir, "oneblock-" + group + "-" + ns, io).forEach((rel, sec) -> allContent.add(ns, group, sec));
        }
        Path lang = packDir.resolve("lang");
        if (Files.isDirectory(lang)) {
            ContentPacks.read(lang, "oneblock-lang-" + ns, io).forEach((file, messages) -> allContent.language(ns, file, messages));
        }
        Path phasesDir = packDir.resolve("phases");
        if (Files.isDirectory(phasesDir)) {
            ContentPacks.read(phasesDir, "oneblock-phases-" + packDir.getFileName(), io).forEach((rel, sec) ->
                    allContent.add(ns, "phase", OneBlockCatalog.phase(ns, rel, sec)));
        }
        Path spreadFile = packDir.resolve("spread.yml");
        if (Files.isRegularFile(spreadFile)) {
            YamlSection raw = YamlLoader.loadFile(
                    "packs/" + packDir.getFileName() + "/spread.yml", spreadFile, YamlLoadOptions.DEFAULT, diag);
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
