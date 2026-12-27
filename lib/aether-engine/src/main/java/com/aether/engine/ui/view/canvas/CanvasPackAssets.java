package com.aether.engine.ui.view.canvas;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.io.AtomicFiles;
import com.aether.engine.ui.view.canvas.CanvasProviders.Glyph;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Deterministic resource-pack asset builder and SHA-256 deduplicated disk writer for Dialog Canvas
 * base assets ({@code pack.mcmeta}, {@code space.json}, {@code t0..t8}, {@code hit0..hitN}, and
 * the four built-in white NineSlice templates). Writes exclusively to Aether's own directory so
 * external resource-pack managers (e.g. CraftEngine {@code registerExternalResourcePack}) can
 * merge assets without directory pollution.
 */
@ThreadSafe
public final class CanvasPackAssets {

    /** Default maximum vertical shift offset pre-generated for built-in NineSlice and hit fonts. */
    public static final int DEFAULT_MAX_OFFSETS = 280;
    private static final String FINGERPRINT_FILE = ".aether-canvas.sha256";
    private static final Logger LOGGER = LoggerFactory.getLogger(CanvasPackAssets.class);

    private final String namespace;
    private final int maxOffsets;
    private final @Nullable Path packDirectory;
    private final Object syncLock = new Object();
    private final AtomicReferenceArray<Glyph> hitCache;
    private final AtomicReferenceArray<Glyph> builtinTileCache;
    private volatile boolean synced;

    public CanvasPackAssets(String namespace, int maxOffsets, @Nullable Path packDirectory) {
        this.namespace = Objects.requireNonNull(namespace, "namespace");
        if (maxOffsets < 1 || maxOffsets > 1024) {
            throw new IllegalArgumentException("Canvas maxOffsets must be in [1, 1024]: " + maxOffsets);
        }
        this.maxOffsets = maxOffsets;
        this.packDirectory = packDirectory;
        this.hitCache = new AtomicReferenceArray<>(maxOffsets);
        this.builtinTileCache = new AtomicReferenceArray<>(WhiteNineSlice.BUILTIN_PREFIXES.length * 9 * maxOffsets);
    }

    public String namespace() { return namespace; }
    public int maxOffsets() { return maxOffsets; }
    public @Nullable Path packDirectory() { return packDirectory; }

    /** Builds the complete in-memory deterministic virtual asset map for this canvas pack. */
    public Map<String, byte[]> buildVirtualFiles() throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        files.put("pack.mcmeta", packMcmetaBytes());
        files.put(SpaceFont.assetPath(namespace), SpaceFont.assetBytes());
        WhiteNineSlice.registerTextShiftFonts(files, namespace, null, 11.0F, 2.0F);
        WhiteNineSlice.registerHitFonts(files, namespace, maxOffsets);
        WhiteNineSlice.registerBuiltins(files, namespace, maxOffsets);
        return files;
    }

    /**
     * Synchronizes all base canvas pack assets to {@link #packDirectory()} using SHA-256
     * fingerprint deduplication and {@link AtomicFiles}. Returns {@code true} when files were
     * written or updated, or {@code false} when already up-to-date or no directory is configured.
     */
    public boolean ensureWrittenToDisk() {
        Path dir = packDirectory;
        if (dir == null) return false;
        if (synced && Files.isRegularFile(dir.resolve(FINGERPRINT_FILE))) return false;
        synchronized (syncLock) {
            if (synced && Files.isRegularFile(dir.resolve(FINGERPRINT_FILE))) return false;
            try {
                Map<String, byte[]> files = buildVirtualFiles();
                String fingerprint = computeFingerprint(files);
                Path fpFile = dir.resolve(FINGERPRINT_FILE);
                if (Files.isRegularFile(fpFile)) {
                    String existing = Files.readString(fpFile, StandardCharsets.UTF_8).strip();
                    if (fingerprint.equals(existing)) {
                        synced = true;
                        return false;
                    }
                }
                for (var entry : files.entrySet()) {
                    AtomicFiles.writeAtomic(dir.resolve(entry.getKey()), entry.getValue());
                }
                AtomicFiles.writeAtomic(fpFile, (fingerprint + "\n").getBytes(StandardCharsets.UTF_8));
                synced = true;
                return true;
            } catch (IOException ex) {
                LOGGER.warn("Failed to synchronize Aether canvas pack assets to {}", dir, ex);
                return false;
            }
        }
    }

    /** Resolves a cached {@code hit} glyph for {@code yOffset} without string parsing or key allocation. */
    Glyph resolveHitGlyph(int yOffset) {
        int y = Math.clamp(yOffset, 0, maxOffsets - 1);
        Glyph cached = hitCache.get(y);
        if (cached != null) return cached;
        Glyph fresh = new Glyph("\uE000", Key.key(namespace, "hit" + y), 8);
        Glyph prev = hitCache.compareAndExchange(y, null, fresh);
        return prev != null ? prev : fresh;
    }

    /** Resolves a cached built-in white NineSlice tile glyph by numeric template and tile indices. */
    Glyph resolveBuiltinTile(int templateIdx, int tileIdx, int yOffset) {
        int y = Math.clamp(yOffset, 0, maxOffsets - 1);
        int slot = ((templateIdx * 9) + tileIdx) * maxOffsets + y;
        Glyph cached = builtinTileCache.get(slot);
        if (cached != null) return cached;
        Glyph fresh = new Glyph(
                WhiteNineSlice.TILE_CHARS[tileIdx],
                Key.key(namespace, WhiteNineSlice.BUILTIN_PREFIXES[templateIdx] + y),
                8
        );
        Glyph prev = builtinTileCache.compareAndExchange(slot, null, fresh);
        return prev != null ? prev : fresh;
    }

    /** Resolves built-in white NineSlice tile and {@code hit} glyphs directly without disk I/O. */
    public @Nullable Glyph resolveBuiltinGlyph(String id, int yOffset) {
        if ("hit".equals(id)) return resolveHitGlyph(yOffset);
        int lastSlash = id.lastIndexOf('/');
        if (lastSlash <= 0 || lastSlash >= id.length() - 1) return null;
        int tplIdx = WhiteNineSlice.builtinTemplateIndex(id.substring(0, lastSlash));
        if (tplIdx < 0) return null;
        int tileIdx = WhiteNineSlice.tileIndex(id.substring(lastSlash + 1));
        return tileIdx >= 0 ? resolveBuiltinTile(tplIdx, tileIdx, yOffset) : null;
    }

    /** Computes a deterministic SHA-256 hex digest over sorted relative paths and file contents. */
    public static String computeFingerprint(Map<String, byte[]> sortedFiles) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (var entry : sortedFiles.entrySet()) {
                md.update(entry.getKey().getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(entry.getValue());
                md.update((byte) 0);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static byte[] packMcmetaBytes() {
        String json = "{\"pack\":{\"description\":\"Aether Dialog Canvas Base Assets\","
                + "\"min_format\":64,\"max_format\":128,\"pack_format\":75}}";
        return json.getBytes(StandardCharsets.UTF_8);
    }
}
