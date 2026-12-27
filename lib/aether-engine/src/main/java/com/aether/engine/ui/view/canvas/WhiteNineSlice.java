package com.aether.engine.ui.view.canvas;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Generates the four built-in 24×24 pure-white NineSlice bitmap templates ({@code builtin/solid},
 * {@code builtin/border}, {@code builtin/glass}, {@code builtin/pill}) along with shift fonts
 * ({@code t0..t8}) and transparent click hit-area tiles ({@code hit}). Pure-white base tiles are
 * tinted on the GPU at runtime via Adventure {@code TextColor} + {@code ShadowColor.none()},
 * eliminating resource-pack rebuilds on theme or color changes.
 */
@ThreadSafe
public final class WhiteNineSlice {

    /** Built-in pure-white opaque rounded-panel template ID. */
    public static final String BUILTIN_SOLID = "builtin/solid";
    /** Built-in pure-white 1px hollow-border template ID. */
    public static final String BUILTIN_BORDER = "builtin/border";
    /** Built-in pure-white translucent glass-panel template ID. */
    public static final String BUILTIN_GLASS = "builtin/glass";
    /** Built-in pure-white pill-rounded template ID. */
    public static final String BUILTIN_PILL = "builtin/pill";

    static final String[] BUILTIN_PREFIXES = {"ns_solid_", "ns_border_", "ns_glass_", "ns_pill_"};
    static final int BUILTIN_SOLID_INDEX = 0;
    static final int BUILTIN_BORDER_INDEX = 1;
    static final int BUILTIN_GLASS_INDEX = 2;
    static final int BUILTIN_PILL_INDEX = 3;

    static final String[] TILE_NAMES = {
            "top-left", "top-center", "top-right",
            "middle-left", "middle-center", "middle-right",
            "bottom-left", "bottom-center", "bottom-right"
    };

    static final String[] TILE_CHARS = {
            "\uE200", "\uE201", "\uE202",
            "\uE203", "\uE204", "\uE205",
            "\uE206", "\uE207", "\uE208"
    };
    private static final List<String> ATLAS_ROWS = List.of("\uE200\uE201\uE202", "\uE203\uE204\uE205", "\uE206\uE207\uE208");
    private static final int WHITE_OPAQUE = 0xFFFFFFFF;
    private static final int WHITE_GLASS = 0xCCFFFFFF;
    private static final int HIT_ALPHA = 0x01FFFFFF;

    private WhiteNineSlice() {}

    /** Returns the PUA character assigned to NineSlice tile {@code tileName}, or {@code null}. */
    public static @Nullable String tileChar(String tileName) {
        int idx = tileIndex(tileName);
        return idx >= 0 ? TILE_CHARS[idx] : null;
    }

    /** Returns the {@code 0..8} tile index for {@code tileName}, or {@code -1} if unknown. */
    static int tileIndex(String tileName) {
        for (int i = 0; i < TILE_NAMES.length; i++) {
            if (TILE_NAMES[i].equals(tileName)) return i;
        }
        return -1;
    }

    /** Returns the {@code 0..3} built-in template index for {@code templateId}, or {@code -1}. */
    static int builtinTemplateIndex(String templateId) {
        return switch (templateId) {
            case BUILTIN_SOLID -> BUILTIN_SOLID_INDEX;
            case BUILTIN_BORDER -> BUILTIN_BORDER_INDEX;
            case BUILTIN_GLASS -> BUILTIN_GLASS_INDEX;
            case BUILTIN_PILL -> BUILTIN_PILL_INDEX;
            default -> -1;
        };
    }

    /** Returns the generated font prefix for a built-in template ID, or {@code null} if not built-in. */
    public static @Nullable String builtinFontPrefix(String templateId) {
        int idx = builtinTemplateIndex(templateId);
        return idx >= 0 ? BUILTIN_PREFIXES[idx] : null;
    }

    /** Registers all four built-in white NineSlice templates as shift-font atlases into {@code files}. */
    public static void registerBuiltins(Map<String, byte[]> files, String namespace, int offsets) throws IOException {
        registerShiftAtlas(files, namespace, "ns_solid_", offsets, buildRoundedRect(24, 24, 2, WHITE_OPAQUE, false));
        registerShiftAtlas(files, namespace, "ns_border_", offsets, buildRoundedRect(24, 24, 2, WHITE_OPAQUE, true));
        registerShiftAtlas(files, namespace, "ns_glass_", offsets, buildRoundedRect(24, 24, 2, WHITE_GLASS, false));
        registerShiftAtlas(files, namespace, "ns_pill_", offsets, buildRoundedRect(24, 24, 6, WHITE_OPAQUE, false));
    }

    /** Registers a custom 3×3 NineSlice PNG atlas (sliced from {@code source}) as shift fonts. */
    public static void registerCustomNineSlice(
            Map<String, byte[]> files, String namespace, String prefix, int offsets,
            BufferedImage source, int left, int top, int right, int bottom
    ) throws IOException {
        if (left < 0 || right < 0 || top < 0 || bottom < 0
                || left + right >= source.getWidth() || top + bottom >= source.getHeight()) {
            throw new IllegalArgumentException("Invalid NineSlice margins for " + prefix);
        }
        BufferedImage atlas = new BufferedImage(24, 24, BufferedImage.TYPE_INT_ARGB);
        int[] sx = {0, left, source.getWidth() - right, source.getWidth()};
        int[] sy = {0, top, source.getHeight() - bottom, source.getHeight()};
        Graphics2D g = atlas.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            for (int row = 0; row < 3; row++) {
                for (int col = 0; col < 3; col++) {
                    g.drawImage(source, col * 8, row * 8, (col + 1) * 8, (row + 1) * 8,
                            sx[col], sy[row], sx[col + 1], sy[row + 1], null);
                }
            }
        } finally {
            g.dispose();
        }
        registerShiftAtlas(files, namespace, prefix, offsets, atlas);
    }

    /** Writes {@code t0..t8} vertical sub-row text shift fonts into {@code files}. */
    public static void registerTextShiftFonts(
            Map<String, byte[]> files, String namespace, @Nullable Key ttfFont, float ttfSize, float ttfOversample
    ) {
        String asciiChars = "[\"\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\","
                + "\"\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\\u0000\","
                + "\" !\\\"#$%&'()*+,-./\","
                + "\"0123456789:;<=>?\","
                + "\"@ABCDEFGHIJKLMNO\","
                + "\"PQRSTUVWXYZ[\\\\]^_\","
                + "\"`abcdefghijklmno\","
                + "\"pqrstuvwxyz{|}~\\u0000\"]";
        for (int offset = 0; offset <= 8; offset++) {
            StringBuilder json = new StringBuilder(512);
            json.append("{\"providers\":[{\"type\":\"bitmap\",\"file\":\"minecraft:font/ascii.png\",\"ascent\":")
                    .append(7 - offset).append(",\"height\":8,\"chars\":").append(asciiChars).append("},");
            if (ttfFont != null) {
                json.append("{\"type\":\"ttf\",\"file\":\"").append(ttfFont.asString())
                        .append("\",\"shift\":[0,").append(-offset)
                        .append("],\"size\":").append(ttfSize)
                        .append(",\"oversample\":").append(ttfOversample).append("},");
            }
            json.append("{\"type\":\"reference\",\"id\":\"minecraft:default\"}]}");
            files.put("assets/" + namespace + "/font/t" + offset + ".json",
                    json.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Writes the 8×8 near-invisible click hit-box bitmap and {@code hit0..hit<N>} fonts. */
    public static void registerHitFonts(Map<String, byte[]> files, String namespace, int offsets) throws IOException {
        BufferedImage hit = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                hit.setRGB(x, y, HIT_ALPHA);
            }
        }
        registerBitmapShiftFonts(files, Key.key(namespace, "font/hit8.png"), namespace,
                "hit", Math.clamp(offsets, 1, 1024), 8, List.of("\uE000"), hit);
    }

    /** Writes a 24×24 NineSlice atlas PNG and {@code <prefix>0..<prefix>(offsets-1).json} shift fonts. */
    public static void registerShiftAtlas(
            Map<String, byte[]> files, String namespace, String prefix, int offsets, BufferedImage atlas
    ) throws IOException {
        registerBitmapShiftFonts(files, Key.key(namespace, "font/" + prefix + "9slice.png"),
                namespace, prefix, offsets, 8, ATLAS_ROWS, atlas);
    }

    /** Writes a bitmap atlas PNG and per-pixel vertical shift font JSON definitions. */
    public static void registerBitmapShiftFonts(
            Map<String, byte[]> files, Key texture, String fontNamespace, String prefix,
            int offsets, int cellHeight, List<String> rows, BufferedImage image
    ) throws IOException {
        Objects.requireNonNull(files, "files");
        if (!isValidPrefix(prefix) || offsets < 1 || offsets > 1024 || cellHeight < 8 || cellHeight > 128
                || rows.isEmpty() || image.getHeight() != rows.size() * cellHeight) {
            throw new IllegalArgumentException("Invalid shift bitmap font layout for " + prefix);
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream(512);
        ImageIO.write(image, "PNG", png);
        files.put("assets/" + texture.namespace() + "/textures/" + texture.value(), png.toByteArray());
        String encodedRows = encodeJsonRows(rows);
        String fileRef = texture.asString();
        for (int offset = 0; offset < offsets; offset++) {
            String json = "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"" + fileRef
                    + "\",\"ascent\":" + (7 - offset) + ",\"height\":" + cellHeight
                    + ",\"chars\":[" + encodedRows + "]}]}";
            files.put("assets/" + fontNamespace + "/font/" + prefix + offset + ".json",
                    json.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static BufferedImage buildRoundedRect(int width, int height, int cornerCut, int argb, boolean borderOnly) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int dist = cornerDistance(x, y, width, height);
                if (dist < cornerCut) continue;
                if (borderOnly) {
                    boolean edge = x == 0 || y == 0 || x == width - 1 || y == height - 1 || dist == cornerCut;
                    if (!edge) continue;
                }
                img.setRGB(x, y, argb);
            }
        }
        return img;
    }

    private static int cornerDistance(int x, int y, int width, int height) {
        int dx = Math.min(x, width - 1 - x);
        int dy = Math.min(y, height - 1 - y);
        return dx + dy;
    }

    private static boolean isValidPrefix(String prefix) {
        if (prefix.isEmpty()) return false;
        for (int i = 0, n = prefix.length(); i < n; i++) {
            char c = prefix.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    private static String encodeJsonRows(List<String> rows) {
        StringBuilder sb = new StringBuilder(rows.size() * 24);
        for (int i = 0, n = rows.size(); i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append('"');
            String row = rows.get(i);
            for (int j = 0, m = row.length(); j < m; j++) {
                char c = row.charAt(j);
                if (c < 0x20 || c > 0x7E) {
                    sb.append("\\u");
                    String hex = Integer.toHexString(c);
                    for (int p = hex.length(); p < 4; p++) sb.append('0');
                    sb.append(hex);
                } else {
                    sb.append(c);
                }
            }
            sb.append('"');
        }
        return sb.toString();
    }
}
