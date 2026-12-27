package com.aether.compat.craftengine;

import com.aether.compat.craftengine.CraftEngineFontReader.MetricsSnapshot;
import com.aether.engine.text.SpriteRef;
import com.aether.engine.ui.view.canvas.CanvasProviders.FontMetricsProvider;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Package-private CraftEngine 26.10 resource-pack inspector reading generated resource-pack
 * directories or ZIP archives to automatically extract exact font glyph advance widths and
 * custom item primary texture {@link SpriteRef}s without requiring manual per-item configuration.
 */
final class CraftEnginePackScanner implements FontMetricsProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(CraftEnginePackScanner.class);
    private static final String[] TEXTURE_PRIORITY = {"layer0", "all", "front", "side", "top", "particle"};
    private static final int MAX_MODEL_PARENT_DEPTH = 4;

    private record CachedSprite(SpriteRef ref, Component component) {}

    private volatile MetricsSnapshot metrics = MetricsSnapshot.EMPTY;
    private volatile Map<String, CachedSprite> itemSprites = Map.of();

    @Override
    public float advance(int codePoint) {
        return metrics.lookup(codePoint);
    }

    @Nullable SpriteRef findItemSprite(String canonicalId) {
        CachedSprite hit = itemSprites.get(canonicalId);
        return hit != null ? hit.ref() : null;
    }

    @Nullable Component findItemSpriteComponent(String canonicalId) {
        CachedSprite hit = itemSprites.get(canonicalId);
        return hit != null ? hit.component() : null;
    }

    int cachedItemSpriteCount() {
        return itemSprites.size();
    }

    void clear() {
        metrics = MetricsSnapshot.EMPTY;
        itemSprites = Map.of();
    }

    void invalidateDynamicCaches() {
        // Retain last consistent snapshots until the next AsyncResourcePackGenerateEvent replaces them.
    }

    /** Inspects the generated CraftEngine folder when available, falling back to the generated ZIP. */
    void scanGenerated(@Nullable Path folder, @Nullable Path zipPath) {
        if (folder != null && Files.isDirectory(folder)) {
            scanPackRoot(folder);
            return;
        }
        scanZip(zipPath);
    }

    /** Inspects an uncompressed resource-pack root directory containing {@code assets/}. */
    void scanPackRoot(@Nullable Path packRoot) {
        if (packRoot == null || !Files.isDirectory(packRoot)) return;
        Path assetsRoot = packRoot.resolve("assets");
        if (!Files.isDirectory(assetsRoot)) return;
        MetricsSnapshot freshMetrics = CraftEngineFontReader.readDefaultFont(assetsRoot);
        Map<String, CachedSprite> freshSprites = extractItemSprites(assetsRoot);
        if (freshMetrics != null) this.metrics = freshMetrics;
        this.itemSprites = freshSprites;
        LOGGER.debug("Scanned CraftEngine resource pack {} (itemSprites={})", packRoot.getFileName(),
                this.itemSprites.size());
    }

    /** Inspects a generated CraftEngine resource-pack ZIP archive directly in read-only mode. */
    void scanZip(@Nullable Path zipPath) {
        if (zipPath == null || !Files.isRegularFile(zipPath)) return;
        URI jarUri = URI.create("jar:" + zipPath.toUri());
        try (FileSystem zipFs = FileSystems.newFileSystem(jarUri, Map.of())) {
            scanPackRoot(zipFs.getPath("/"));
        } catch (IOException | RuntimeException ex) {
            LOGGER.warn("Failed to inspect CraftEngine resource pack zip {}", zipPath, ex);
        }
    }

    private static Map<String, CachedSprite> extractItemSprites(Path assetsRoot) {
        Map<String, CachedSprite> out = new HashMap<>();
        try (var namespaces = Files.list(assetsRoot)) {
            for (Path nsDir : namespaces.toList()) {
                if (!Files.isDirectory(nsDir)) continue;
                String ns = dirName(nsDir);
                if (ns.isEmpty() || "minecraft".equals(ns)) continue;
                Path itemsDir = nsDir.resolve("items");
                if (Files.isDirectory(itemsDir)) {
                    scanNamespaceItems(assetsRoot, ns, itemsDir, out);
                }
            }
        } catch (IOException ex) {
            LOGGER.debug("Failed listing resource-pack namespaces: {}", ex.getMessage());
        }
        return out.isEmpty() ? Map.of() : Map.copyOf(out);
    }

    private static void scanNamespaceItems(
            Path assetsRoot, String ns, Path itemsDir, Map<String, CachedSprite> out
    ) throws IOException {
        try (var stream = Files.walk(itemsDir)) {
            for (Path file : stream.toList()) {
                if (!Files.isRegularFile(file)) continue;
                String rel = itemsDir.relativize(file).toString().replace('\\', '/');
                if (!rel.endsWith(".json")) continue;
                String itemId = rel.substring(0, rel.length() - 5).toLowerCase(Locale.ROOT);
                JsonObject def = CraftEngineFontReader.readJson(file);
                SpriteRef ref = resolveSpriteFromItemDef(assetsRoot, def);
                if (ref != null) {
                    out.put(ns.toLowerCase(Locale.ROOT) + ":" + itemId, new CachedSprite(ref, ref.toComponent()));
                }
            }
        }
    }

    private static @Nullable SpriteRef resolveSpriteFromItemDef(Path assetsRoot, @Nullable JsonObject itemDef) {
        if (itemDef == null) return null;
        String modelRef = findFirstModelPath(itemDef.get("model"), 0);
        if (modelRef == null) return null;
        return resolveModelTexture(assetsRoot, modelRef, 0);
    }

    private static @Nullable String findFirstModelPath(@Nullable JsonElement elem, int depth) {
        if (elem == null || depth > 5 || !elem.isJsonObject()) return null;
        JsonObject obj = elem.getAsJsonObject();
        JsonElement modelField = obj.get("model");
        if (modelField != null && modelField.isJsonPrimitive() && modelField.getAsJsonPrimitive().isString()) {
            return modelField.getAsString();
        }
        String nested = findFirstModelPath(modelField, depth + 1);
        if (nested != null) return nested;
        nested = findFirstModelPath(obj.get("fallback"), depth + 1);
        if (nested != null) return nested;
        return findFirstModelPath(obj.get("on_false"), depth + 1);
    }

    private static @Nullable SpriteRef resolveModelTexture(Path assetsRoot, String rawModelKey, int depth) {
        if (depth >= MAX_MODEL_PARENT_DEPTH) return null;
        int colon = rawModelKey.indexOf(':');
        String ns = colon > 0 ? rawModelKey.substring(0, colon) : "minecraft";
        String path = colon > 0 ? rawModelKey.substring(colon + 1) : rawModelKey;
        Path modelFile = assetsRoot.resolve(ns).resolve("models").resolve(path + ".json");
        if (!Files.isRegularFile(modelFile)) return null;
        JsonObject model = CraftEngineFontReader.readJson(modelFile);
        if (model == null) return null;
        JsonElement texElem = model.get("textures");
        if (texElem != null && texElem.isJsonObject()) {
            String tex = selectPrimaryTexture(texElem.getAsJsonObject());
            if (tex != null) return textureToSpriteRef(tex);
        }
        JsonElement parentElem = model.get("parent");
        if (parentElem != null && parentElem.isJsonPrimitive() && parentElem.getAsJsonPrimitive().isString()) {
            return resolveModelTexture(assetsRoot, parentElem.getAsString(), depth + 1);
        }
        return null;
    }

    private static @Nullable String selectPrimaryTexture(JsonObject textures) {
        for (String key : TEXTURE_PRIORITY) {
            String val = readConcreteTexture(textures, key);
            if (val != null) return val;
        }
        for (var entry : textures.entrySet()) {
            String val = readConcreteTexture(textures, entry.getKey());
            if (val != null) return val;
        }
        return null;
    }

    private static @Nullable String readConcreteTexture(JsonObject textures, String key) {
        String current = key;
        for (int hops = 0; hops < 4; hops++) {
            JsonElement elem = textures.get(current);
            if (elem == null || !elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) return null;
            String val = elem.getAsString().strip();
            if (val.isEmpty()) return null;
            if (val.charAt(0) != '#') return val;
            current = val.substring(1);
        }
        return null;
    }

    private static @Nullable SpriteRef textureToSpriteRef(String rawTexture) {
        String s = rawTexture.strip();
        if (s.endsWith(".png")) s = s.substring(0, s.length() - 4);
        int colon = s.indexOf(':');
        String ns = colon > 0 ? s.substring(0, colon) : "minecraft";
        String path = colon > 0 ? s.substring(colon + 1) : s;
        if (path.startsWith("textures/")) path = path.substring(9);
        if (!Key.parseable(ns + ":" + path)) return null;
        Key atlas = path.startsWith("block/") ? SpriteRef.ATLAS_BLOCKS : SpriteRef.ATLAS_ITEMS;
        return new SpriteRef(atlas, Key.key(ns, path));
    }

    private static String dirName(Path dir) {
        Path name = dir.getFileName();
        if (name == null) return "";
        String raw = name.toString();
        return raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
    }
}
