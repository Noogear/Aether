package com.aether.sky.addon.oneblock.stage;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlSection;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Internal OneBlock class {@code OneBlockPhasePack}. */
public final class OneBlockPhasePack {

    /** Internal OneBlock record {@code PhaseSource}. */
    public record PhaseSource(String defaultId, String sourcePath, YamlSection root) {}

    private OneBlockPhasePack() {}

    /** Validates and sorts all enabled phases loaded recursively from {@code phases/**&#47;*.yml}. */
    public static @Nullable PhaseCatalog compilePhaseCatalog(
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

    public static PhaseCatalog compileValidated(Map<String, YamlSection> rawFiles) {
        List<PhaseSource> list = new ArrayList<>(rawFiles.size());
        rawFiles.forEach((key, sec) -> list.add(new PhaseSource(key, "phases/" + key, sec)));
        return compileValidated(list);
    }

    public static PhaseCatalog compileValidated(List<PhaseSource> rawFiles) {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        Map<String, PhaseConfig> phases = new LinkedHashMap<>(rawFiles.size());
        for (PhaseSource src : rawFiles) {
            PhaseConfig decoded = OneBlockConfigCodec.decodePhaseFile(
                    src.defaultId(), src.root(), diag, VirtualBlockTypes::isMineableFullCube
            );
            if (decoded != null) phases.put(src.sourcePath(), decoded);
        }
        PhaseCatalog compiled = diag.hasErrors() ? null : compilePhaseCatalog(phases, "", diag);
        diag.throwIfErrors("oneblock-phases");
        return Objects.requireNonNull(compiled, "PhaseCatalog");
    }
}
