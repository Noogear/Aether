package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigDirectoryHandle;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlSync;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseConfig;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Atomic two-phase reloadable directory pack loading per-phase YAML files from {@code phases/*.yml}
 * via {@link ConfigDirectoryHandle} and compiling them into a sorted {@link PhaseCatalog}.
 */
@ThreadSafe
final class OneBlockPhasePack implements Reloadable, Supplier<PhaseCatalog> {

    static final List<String> DEFAULT_FILES = List.of(
            "01_plains.yml",
            "02_underground.yml",
            "03_forest.yml",
            "04_depths.yml",
            "05_nether.yml",
            "06_end.yml"
    );

    private final ConfigDirectoryHandle<PhaseConfig> directoryHandle;
    private final @Nullable Runnable onReloaded;
    private volatile PhaseCatalog catalog;

    private OneBlockPhasePack(ConfigDirectoryHandle<PhaseConfig> directoryHandle, @Nullable Runnable onReloaded) {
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
        var builder = ConfigDirectoryHandle.<PhaseConfig>builder(
                        "oneblock-phases", phasesDir, OneBlockConfigCodec::decodePhaseFile
                )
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

    /** Validates and sorts all enabled phases loaded from {@code phases/*.yml}. */
    static @Nullable PhaseCatalog compilePhaseCatalog(
            Collection<PhaseConfig> phases, String sourceName, ConfigDiagnostics diag
    ) {
        if (phases.isEmpty()) {
            diag.error(SourceSpan.ofSource(sourceName), "", "OneBlock phases/ requires at least one enabled phase");
            return null;
        }
        Set<String> seenIds = new HashSet<>(phases.size());
        for (PhaseConfig phase : phases) {
            if (!seenIds.add(phase.id())) {
                diag.error(SourceSpan.ofSource(sourceName), "", "Duplicate OneBlock phase id: " + phase.id());
                return null;
            }
        }
        List<PhaseConfig> sorted = new ArrayList<>(phases);
        sorted.sort(Comparator.comparingLong(PhaseConfig::unlockAt).thenComparing(PhaseConfig::id));
        if (sorted.getFirst().unlockAt() != 0L) {
            diag.error(SourceSpan.ofSource(sourceName), "", "OneBlock phases/ must include an unlock-at: 0 phase");
            return null;
        }
        return new PhaseCatalog(sorted);
    }

    private static PhaseCatalog compileValidated(Map<String, PhaseConfig> entries) {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        PhaseCatalog compiled = compilePhaseCatalog(entries.values(), "phases/", diag);
        diag.throwIfErrors("oneblock-phases");
        return Objects.requireNonNull(compiled, "PhaseCatalog");
    }
}
