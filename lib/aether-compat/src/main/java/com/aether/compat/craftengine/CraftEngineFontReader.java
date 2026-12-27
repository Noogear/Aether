package com.aether.compat.craftengine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Package-private Minecraft Java resource-pack font metric reader extracting exact pixel
 * advances from {@code space}, {@code bitmap}, and {@code reference} font providers into a
 * primitive array snapshot.
 */
final class CraftEngineFontReader {

    private static final Logger LOGGER = LoggerFactory.getLogger(CraftEngineFontReader.class);
    private static final int BMP_SIZE = 65536;
    private static final int MAX_REF_DEPTH = 6;

    record MetricsSnapshot(float[] bmpAdvances, int[] astralKeys, float[] astralValues) {
        static final MetricsSnapshot EMPTY = new MetricsSnapshot(new float[0], new int[0], new float[0]);

        float lookup(int codePoint) {
            if (codePoint >= 0 && codePoint < bmpAdvances.length) {
                return bmpAdvances[codePoint];
            }
            if (astralKeys.length == 0) return 0.0F;
            int idx = Arrays.binarySearch(astralKeys, codePoint);
            return idx >= 0 ? astralValues[idx] : 0.0F;
        }
    }

    private final Path assetsRoot;
    private final float[] bmp = new float[BMP_SIZE];
    private int[] astralKeys = new int[16];
    private float[] astralVals = new float[16];
    private int astralCount;
    private boolean anyLoaded;
    private final Set<String> visited = new HashSet<>();

    private CraftEngineFontReader(Path assetsRoot) {
        this.assetsRoot = assetsRoot;
    }

    static @Nullable MetricsSnapshot readDefaultFont(Path assetsRoot) {
        if (!Files.isDirectory(assetsRoot)) return null;
        CraftEngineFontReader reader = new CraftEngineFontReader(assetsRoot);
        reader.loadFont("minecraft", "default", 0);
        return reader.anyLoaded ? reader.buildSnapshot() : null;
    }

    private void loadFont(String namespace, String name, int depth) {
        if (depth >= MAX_REF_DEPTH) return;
        String id = namespace + ":" + name;
        if (!visited.add(id)) return;
        Path fontFile = assetsRoot.resolve(namespace).resolve("font").resolve(name + ".json");
        if (!Files.isRegularFile(fontFile)) return;
        JsonObject root = readJson(fontFile);
        if (root == null) return;
        JsonElement provElem = root.get("providers");
        if (provElem == null || !provElem.isJsonArray()) return;
        JsonArray providers = provElem.getAsJsonArray();
        for (int i = 0, n = providers.size(); i < n; i++) {
            JsonElement item = providers.get(i);
            if (item != null && item.isJsonObject()) {
                readProvider(item.getAsJsonObject(), depth);
            }
        }
    }

    private void readProvider(JsonObject provider, int depth) {
        String type = stringField(provider, "type");
        if (type == null) return;
        switch (type) {
            case "space" -> readSpaceProvider(provider);
            case "bitmap" -> readBitmapProvider(provider);
            case "reference" -> readReferenceProvider(provider, depth);
            default -> {}
        }
    }

    private void readSpaceProvider(JsonObject provider) {
        JsonElement advElem = provider.get("advances");
        if (advElem == null || !advElem.isJsonObject()) return;
        for (var entry : advElem.getAsJsonObject().entrySet()) {
            String key = entry.getKey();
            JsonElement val = entry.getValue();
            if (key.isEmpty() || val == null || !val.isJsonPrimitive()) continue;
            if (key.codePointCount(0, key.length()) != 1) continue;
            float adv = val.getAsFloat();
            if (adv > 0.0F) putIfAbsent(key.codePointAt(0), adv);
        }
    }

    private void readBitmapProvider(JsonObject provider) {
        String fileRef = stringField(provider, "file");
        JsonElement charsElem = provider.get("chars");
        if (fileRef == null || charsElem == null || !charsElem.isJsonArray()) return;
        JsonArray rows = charsElem.getAsJsonArray();
        if (rows.isEmpty()) return;
        BufferedImage img = loadTexture(fileRef);
        if (img == null) return;
        int height = intField(provider, "height", 8);
        int rowCount = rows.size();
        int cellH = img.getHeight() / rowCount;
        if (cellH < 1) return;
        float scale = height / (float) cellH;
        for (int r = 0; r < rowCount; r++) {
            String row = rows.get(r).getAsString();
            int cols = row.codePointCount(0, row.length());
            if (cols < 1) continue;
            int cellW = img.getWidth() / cols;
            if (cellW < 1) continue;
            scanBitmapRow(img, row, r, cellW, cellH, scale);
        }
    }

    private void scanBitmapRow(BufferedImage img, String row, int r, int cellW, int cellH, float scale) {
        int col = 0;
        for (int i = 0, n = row.length(); i < n;) {
            int cp = row.codePointAt(i);
            i += Character.charCount(cp);
            if (cp != 0) {
                int usedCols = measureOpaqueWidth(img, col * cellW, r * cellH, cellW, cellH);
                float adv = Math.max(1.0F, Math.round(usedCols * scale) + 1.0F);
                putIfAbsent(cp, adv);
            }
            col++;
        }
    }

    private static int measureOpaqueWidth(BufferedImage img, int ox, int oy, int w, int h) {
        for (int x = w - 1; x >= 0; x--) {
            for (int y = 0; y < h; y++) {
                int alpha = (img.getRGB(ox + x, oy + y) >>> 24) & 0xFF;
                if (alpha > 0) return x + 1;
            }
        }
        return 0;
    }

    private void readReferenceProvider(JsonObject provider, int depth) {
        String id = stringField(provider, "id");
        if (id == null) return;
        int colon = id.indexOf(':');
        String ns = colon > 0 ? id.substring(0, colon) : "minecraft";
        String name = colon > 0 ? id.substring(colon + 1) : id;
        loadFont(ns, name, depth + 1);
    }

    private @Nullable BufferedImage loadTexture(String rawRef) {
        int colon = rawRef.indexOf(':');
        String ns = colon > 0 ? rawRef.substring(0, colon) : "minecraft";
        String rel = colon > 0 ? rawRef.substring(colon + 1) : rawRef;
        Path png = assetsRoot.resolve(ns).resolve("textures").resolve(rel);
        if (!Files.isRegularFile(png)) return null;
        try (InputStream in = Files.newInputStream(png)) {
            return ImageIO.read(in);
        } catch (IOException ignored) {
            return null;
        }
    }

    private void putIfAbsent(int cp, float adv) {
        anyLoaded = true;
        if (cp >= 0 && cp < BMP_SIZE) {
            if (bmp[cp] == 0.0F) bmp[cp] = adv;
            return;
        }
        for (int i = 0; i < astralCount; i++) {
            if (astralKeys[i] == cp) return;
        }
        if (astralCount == astralKeys.length) {
            astralKeys = Arrays.copyOf(astralKeys, astralKeys.length * 2);
            astralVals = Arrays.copyOf(astralVals, astralVals.length * 2);
        }
        astralKeys[astralCount] = cp;
        astralVals[astralCount] = adv;
        astralCount++;
    }

    private MetricsSnapshot buildSnapshot() {
        if (astralCount == 0) return new MetricsSnapshot(bmp, new int[0], new float[0]);
        long[] packed = new long[astralCount];
        for (int i = 0; i < astralCount; i++) {
            packed[i] = (((long) astralKeys[i]) << 32) | (Float.floatToRawIntBits(astralVals[i]) & 0xFFFFFFFFL);
        }
        Arrays.sort(packed);
        int[] keys = new int[astralCount];
        float[] vals = new float[astralCount];
        for (int i = 0; i < astralCount; i++) {
            keys[i] = (int) (packed[i] >>> 32);
            vals[i] = Float.intBitsToFloat((int) packed[i]);
        }
        return new MetricsSnapshot(bmp, keys, vals);
    }

    static @Nullable JsonObject readJson(Path file) {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            JsonElement elem = JsonParser.parseReader(reader);
            return elem != null && elem.isJsonObject() ? elem.getAsJsonObject() : null;
        } catch (IOException | RuntimeException ex) {
            LOGGER.debug("Skipping unreadable pack JSON {}: {}", file, ex.getMessage());
            return null;
        }
    }

    private static @Nullable String stringField(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) ? e.getAsString() : null;
    }

    private static int intField(JsonObject obj, String key, int fallback) {
        JsonElement e = obj.get(key);
        return (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) ? e.getAsInt() : fallback;
    }
}
