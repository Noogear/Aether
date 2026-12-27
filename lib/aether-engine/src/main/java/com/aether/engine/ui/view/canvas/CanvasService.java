package com.aether.engine.ui.view.canvas;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.ui.view.canvas.CanvasProviders.EmojiEntry;
import com.aether.engine.ui.view.canvas.CanvasProviders.EmojiProvider;
import com.aether.engine.ui.view.canvas.CanvasProviders.FontMetricsProvider;
import com.aether.engine.ui.view.canvas.CanvasProviders.Glyph;
import com.aether.engine.ui.view.canvas.CanvasProviders.GlyphProvider;
import com.aether.engine.ui.view.canvas.CanvasProviders.OffsetProvider;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared Dialog Canvas service owning base resource-pack asset synthesis, pixel-width metrics,
 * fallback {@link SpaceFont} offsets, and pluggable L2 SPI bindings for external providers
 * (such as CraftEngine {@code OffsetFont}, {@code CraftEngineImages}, {@code JavaFontResolver},
 * and {@code Emoji} integration installed by {@code lib:aether-compat}).
 */
@ThreadSafe
public final class CanvasService implements AutoCloseable {

    private static final GlyphProvider[] EMPTY_GLYPHS = new GlyphProvider[0];

    private final CanvasPackAssets assets;
    private final SpaceFont fallbackSpace;
    private final Key[] textShiftFonts;
    private final PixelWidthMetrics metrics = new PixelWidthMetrics();
    private final @Nullable Path glyphWidthsPath;
    private final @Nullable Executor diskExecutor;

    private final AtomicReference<@Nullable OffsetProvider> offsetProvider = new AtomicReference<>();
    private final AtomicReference<@Nullable EmojiProvider> emojiProvider = new AtomicReference<>();
    private final Object glyphLock = new Object();
    private volatile GlyphProvider[] glyphProviders = EMPTY_GLYPHS;

    /** Creates a standalone headless-friendly {@link CanvasService} without disk output. */
    public CanvasService() {
        this(SpaceFont.DEFAULT_NAMESPACE, CanvasPackAssets.DEFAULT_MAX_OFFSETS, null, null, null);
    }

    /** Creates a {@link CanvasService} syncing base assets into {@code packDirectory}. */
    public CanvasService(
            String namespace,
            int maxOffsets,
            @Nullable Path packDirectory,
            @Nullable Path glyphWidthsPath,
            @Nullable Executor diskExecutor
    ) {
        this.assets = new CanvasPackAssets(namespace, maxOffsets, packDirectory);
        this.fallbackSpace = new SpaceFont(SpaceFont.font(namespace));
        this.textShiftFonts = buildTextShiftFonts(namespace);
        this.glyphWidthsPath = glyphWidthsPath;
        this.diskExecutor = diskExecutor;
        if (glyphWidthsPath != null) {
            metrics.reloadOverridesYaml(glyphWidthsPath);
        }
    }

    /** Returns the hub-installed {@link CanvasService}, or {@code null} in standalone tests. */
    public static @Nullable CanvasService sharedOrNull() {
        return AetherServiceHub.find(CanvasService.class);
    }

    public String namespace() { return assets.namespace(); }
    public CanvasPackAssets assets() { return assets; }
    public @Nullable Path packDirectory() { return assets.packDirectory(); }
    public PixelWidthMetrics metrics() { return metrics; }

    /** Returns the {@code t0..t8} vertical sub-row shift font key for {@code ascentOffset}. */
    public Key textShiftFont(int ascentOffset) {
        return textShiftFonts[Math.clamp(ascentOffset, 0, textShiftFonts.length - 1)];
    }

    /** Schedules asynchronous synchronization of base canvas pack assets on the disk lane. */
    public void schedulePackSync() {
        if (assets.packDirectory() == null) return;
        if (diskExecutor != null) {
            diskExecutor.execute(assets::ensureWrittenToDisk);
        } else {
            assets.ensureWrittenToDisk();
        }
    }

    /** Synchronously guarantees base canvas assets exist on disk before resource-pack bundling. */
    public boolean ensurePackWritten() {
        return assets.ensureWrittenToDisk();
    }

    /** Reloads optional {@code glyph-widths.yml} overrides from disk. */
    public void reloadGlyphWidths() {
        if (glyphWidthsPath != null) {
            metrics.reloadOverridesYaml(glyphWidthsPath);
        }
    }

    /** Registers an external horizontal offset provider (e.g. CraftEngine {@code OffsetFont}). */
    public Registration registerOffsetProvider(OffsetProvider provider) {
        Objects.requireNonNull(provider, "provider");
        offsetProvider.set(provider);
        return () -> offsetProvider.compareAndSet(provider, null);
    }

    /** Registers an external bitmap/image glyph provider checked before built-in templates. */
    public Registration registerGlyphProvider(GlyphProvider provider) {
        Objects.requireNonNull(provider, "provider");
        synchronized (glyphLock) {
            GlyphProvider[] prev = glyphProviders;
            GlyphProvider[] next = new GlyphProvider[prev.length + 1];
            System.arraycopy(prev, 0, next, 0, prev.length);
            next[prev.length] = provider;
            glyphProviders = next;
        }
        return () -> removeGlyphProvider(provider);
    }

    /** Registers a live font-metrics provider (e.g. CraftEngine {@code JavaFontResolver}). */
    public Registration registerFontMetricsProvider(FontMetricsProvider provider) {
        Objects.requireNonNull(provider, "provider");
        metrics.setLiveProvider(provider);
        return () -> metrics.setLiveProvider(null);
    }

    /** Registers an external emoji replacement and catalog provider. */
    public Registration registerEmojiProvider(EmojiProvider provider) {
        Objects.requireNonNull(provider, "provider");
        emojiProvider.set(provider);
        return () -> emojiProvider.compareAndSet(provider, null);
    }

    /** Produces a horizontal cursor move component using the active offset provider or fallback {@link SpaceFont}. */
    public Component move(int pixels) {
        if (pixels == 0) return Component.empty();
        OffsetProvider ext = offsetProvider.get();
        if (ext != null) {
            Component moved = ext.move(pixels);
            if (moved != null) return moved;
        }
        return fallbackSpace.move(pixels);
    }

    /** Resolves a cached {@code hit} glyph directly without string lookup. */
    Glyph resolveHitGlyph(int yOffset) {
        return assets.resolveHitGlyph(yOffset);
    }

    /** Resolves a cached built-in white NineSlice tile directly by template and tile indices. */
    Glyph resolveBuiltinTile(int templateIdx, int tileIdx, int yOffset) {
        return assets.resolveBuiltinTile(templateIdx, tileIdx, yOffset);
    }

    /** Resolves a named glyph from registered external providers first, then built-in white NineSlice/hit tiles. */
    public @Nullable Glyph resolveGlyph(String id, int yOffset) {
        if (id.isEmpty()) return null;
        GlyphProvider[] active = glyphProviders;
        for (int i = 0, n = active.length; i < n; i++) {
            Glyph found = active[i].find(id, yOffset);
            if (found != null) return found;
        }
        return assets.resolveBuiltinGlyph(id, yOffset);
    }

    /** Replaces viewer-permitted emoji keywords in {@code input} using the active emoji provider if present. */
    public Component replaceEmojis(Component input, @Nullable Player viewer) {
        EmojiProvider provider = emojiProvider.get();
        return provider != null ? provider.replaceEmojis(input, viewer) : input;
    }

    /** Lists emojis accessible to {@code viewer} from the active emoji provider, or an empty list. */
    public List<EmojiEntry> availableEmojis(@Nullable Player viewer) {
        EmojiProvider provider = emojiProvider.get();
        return provider != null ? provider.availableEmojis(viewer) : List.of();
    }

    @Override
    public void close() {
        offsetProvider.set(null);
        emojiProvider.set(null);
        metrics.setLiveProvider(null);
        synchronized (glyphLock) {
            glyphProviders = EMPTY_GLYPHS;
        }
    }

    private void removeGlyphProvider(GlyphProvider target) {
        synchronized (glyphLock) {
            GlyphProvider[] prev = glyphProviders;
            int idx = -1;
            for (int i = 0; i < prev.length; i++) {
                if (prev[i] == target) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) return;
            if (prev.length == 1) {
                glyphProviders = EMPTY_GLYPHS;
                return;
            }
            GlyphProvider[] next = new GlyphProvider[prev.length - 1];
            System.arraycopy(prev, 0, next, 0, idx);
            System.arraycopy(prev, idx + 1, next, idx, prev.length - idx - 1);
            glyphProviders = next;
        }
    }

    private static Key[] buildTextShiftFonts(String namespace) {
        Key[] out = new Key[9];
        for (int i = 0; i < 9; i++) {
            out[i] = Key.key(namespace, "t" + i);
        }
        return out;
    }
}
