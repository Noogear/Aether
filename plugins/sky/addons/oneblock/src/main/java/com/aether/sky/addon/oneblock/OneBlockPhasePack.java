package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigDirectoryHandle;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseConfig;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Atomic two-phase reloadable directory pack loading per-phase YAML files and reusable entry
 * templates recursively from {@code phases/**&#47;*.yml} via {@link ConfigDirectoryHandle}.
 */
@ThreadSafe
final class OneBlockPhasePack implements Reloadable, Supplier<PhaseCatalog> {

    static final List<String> DEFAULT_FILES = List.of(
            "vanilla/overworld/01_plains.yml",
            "vanilla/overworld/02_mineshaft.yml",
            "vanilla/overworld/03_woodland_ruins.yml",
            "vanilla/overworld/04_arid_mesa.yml",
            "vanilla/overworld/05_mangrove_swamp.yml",
            "vanilla/overworld/06_jungle_temple.yml",
            "vanilla/overworld/07_ocean_monument.yml",
            "vanilla/overworld/08_alpine_glacier.yml",
            "vanilla/overworld/09_lush_geode.yml",
            "vanilla/overworld/10_pale_mansion.yml",
            "vanilla/overworld/11_mushroom_haven.yml",
            "vanilla/overworld/12_trial_deepslate.yml",
            "vanilla/overworld/13_ancient_sculk.yml",
            "vanilla/nether/14_nether_fortress.yml",
            "vanilla/nether/15_basalt_bastion.yml",
            "vanilla/end/16_end_city.yml"
    );

    private final ConfigDirectoryHandle<YamlSection> directoryHandle;
    private final @Nullable Runnable onReloaded;
    private volatile PhaseCatalog catalog;

    private OneBlockPhasePack(ConfigDirectoryHandle<YamlSection> directoryHandle, @Nullable Runnable onReloaded) {
        this.directoryHandle = directoryHandle;
        this.onReloaded = onReloaded;
        this.catalog = compileValidated(directoryHandle.get());
    }

    static OneBlockPhasePack open(
            Path phasesDir,
            Function<String, @Nullable InputStream> resourceLookup,
            @Nullable Executor ioExecutor,
            @Nullable Runnable onReloaded
    ) {
        Objects.requireNonNull(phasesDir, "phasesDir");
        Objects.requireNonNull(resourceLookup, "resourceLookup");
        var builder = ConfigDirectoryHandle.<YamlSection>builder(
                        "oneblock-phases", phasesDir, (id, root, diag) -> root
                )
                .recursive(true)
                .syncMode(YamlSync.SyncMode.CREATE_ONLY)
                .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.FAIL_FAST_ALL)
                .ioExecutor(ioExecutor);
        for (String file : DEFAULT_FILES) {
            String resourcePath = "phases/" + file;
            builder.defaultFile(file, () -> resourceLookup.apply(resourcePath));
        }
        return new OneBlockPhasePack(builder.build(), onReloaded);
    }

    @Override
    public PhaseCatalog get() {
        return catalog;
    }

    @Override
    public String reloadName() {
        return directoryHandle.reloadName();
    }

    @Override
    public StageId stage() {
        return directoryHandle.stage();
    }

    @Override
    public Set<StageId> dependsOn() {
        return directoryHandle.dependsOn();
    }

    @Override
    public Prepared prepareReload() {
        PhaseCatalog previous = this.catalog;
        Prepared dirPrepared = directoryHandle.prepareReload();
        return new Prepared() {
            @Override
            public void commit() throws Exception {
                dirPrepared.commit();
                try {
                    catalog = compileValidated(directoryHandle.get());
                } catch (RuntimeException ex) {
                    dirPrepared.rollback();
                    catalog = previous;
                    throw ex;
                }
            }

            @Override
            public void rollback() {
                dirPrepared.rollback();
                catalog = previous;
            }

            @Override
            public void afterCommit() {
                dirPrepared.afterCommit();
                if (onReloaded != null) onReloaded.run();
            }

            @Override
            public void abort() {
                dirPrepared.abort();
            }
        };
    }

    /** Validates and sorts all enabled phases loaded recursively from {@code phases/**&#47;*.yml}. */
    static @Nullable PhaseCatalog compilePhaseCatalog(
            Map<String, PhaseConfig> entries, String sourceName, ConfigDiagnostics diag
    ) {
        if (entries.isEmpty()) {
            diag.error(SourceSpan.ofSource(sourceName), "", "OneBlock phases/ requires at least one enabled phase");
            return null;
        }
        Map<String, String> seenSources = new HashMap<>(entries.size());
        for (Map.Entry<String, PhaseConfig> entry : entries.entrySet()) {
            String entryPath = entry.getKey();
            PhaseConfig phase = entry.getValue();
            String previous = seenSources.putIfAbsent(phase.id(), entryPath);
            if (previous != null) {
                diag.error(SourceSpan.ofSource(sourceName + entryPath), "",
                        "Duplicate OneBlock phase id '" + phase.id()
                                + "' (already defined in " + sourceName + previous + ")");
                return null;
            }
        }
        List<PhaseConfig> sorted = new ArrayList<>(entries.values());
        sorted.sort(Comparator.comparingLong(PhaseConfig::unlockAt).thenComparing(PhaseConfig::id));
        if (sorted.getFirst().unlockAt() != 0L) {
            diag.error(SourceSpan.ofSource(sourceName), "", "OneBlock phases/ must include an unlock-at: 0 phase");
            return null;
        }
        return new PhaseCatalog(sorted);
    }

    private static PhaseCatalog compileValidated(Map<String, YamlSection> rawFiles) {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        Map<String, YamlSection> globalTemplates = collectGlobalTemplates(rawFiles, diag);
        Map<String, PhaseConfig> phases = new LinkedHashMap<>(rawFiles.size());
        for (var e : rawFiles.entrySet()) {
            if (OneBlockConfigCodec.isTemplateOnlyFile(e.getValue())) continue;
            PhaseConfig decoded = OneBlockConfigCodec.decodePhaseFile(
                    e.getKey(), e.getValue(), globalTemplates, diag, VirtualBlockTypes::isMineableFullCube
            );
            if (decoded != null) phases.put(e.getKey(), decoded);
        }
        PhaseCatalog compiled = diag.hasErrors() ? null : compilePhaseCatalog(phases, "phases/", diag);
        diag.throwIfErrors("oneblock-phases");
        return Objects.requireNonNull(compiled, "PhaseCatalog");
    }

    private static Map<String, YamlSection> collectGlobalTemplates(
            Map<String, YamlSection> rawFiles, ConfigDiagnostics diag
    ) {
        Map<String, YamlSection> templates = new LinkedHashMap<>();
        Map<String, String> ownerById = new HashMap<>();
        for (var file : rawFiles.entrySet()) {
            if (!OneBlockConfigCodec.isTemplateOnlyFile(file.getValue())) continue;
            Map<String, YamlSection> extracted = OneBlockConfigCodec.extractTemplates(file.getValue(), diag);
            for (var tpl : extracted.entrySet()) {
                String prev = ownerById.putIfAbsent(tpl.getKey(), file.getKey());
                if (prev != null) {
                    diag.error(SourceSpan.ofSource("phases/" + file.getKey()), "templates." + tpl.getKey(),
                            "Duplicate OneBlock template '" + tpl.getKey()
                                    + "' (already defined in phases/" + prev + ")");
                } else {
                    templates.put(tpl.getKey(), tpl.getValue());
                }
            }
        }
        return templates;
    }
}
