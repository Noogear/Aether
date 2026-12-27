package com.aether.compat.craftengine;

import com.aether.engine.text.SpriteRef;
import com.aether.engine.ui.view.canvas.CanvasService;
import com.aether.engine.ui.view.canvas.SpaceFont;
import net.kyori.adventure.key.Key;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link CraftEnginePackScanner} extraction of font glyph advances (space + bitmap PNG
 * alpha bounds) and custom item primary texture {@link SpriteRef}s from both uncompressed
 * resource-pack folders and generated ZIP archives.
 */
final class CraftEngineCanvasBridgeTest {

    @Test
    void packScannerExtractsSpaceAndBitmapGlyphWidthsPlusCustomItemSprites(@TempDir Path tempDir) throws Exception {
        // 8x8 bitmap glyph with opaque pixels spanning x=0..4 -> usedWidth=5 -> advance = 5 + 1 = 6px
        BufferedImage glyphPng = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 5; x++) {
                glyphPng.setRGB(x, y, 0xFFFFFFFF);
            }
        }
        ByteArrayOutputStream pngBytes = new ByteArrayOutputStream();
        ImageIO.write(glyphPng, "PNG", pngBytes);

        Path packZip = tempDir.resolve("resource_pack.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(packZip))) {
            putUtf8(zos, "pack.mcmeta", "{\"pack\":{\"pack_format\":75,\"description\":\"test\"}}");
            putBytes(zos, "assets/demo/textures/font/custom.png", pngBytes.toByteArray());
            putUtf8(zos, "assets/minecraft/font/default.json", """
                    {
                      "providers": [
                        {
                          "type": "space",
                          "advances": {
                            "\\uE900": 13
                          }
                        },
                        {
                          "type": "bitmap",
                          "file": "demo:font/custom.png",
                          "height": 8,
                          "ascent": 7,
                          "chars": ["\\uE901"]
                        }
                      ]
                    }
                    """);
            putUtf8(zos, "assets/demo/items/ruby_sword.json", """
                    {
                      "model": {
                        "type": "minecraft:model",
                        "model": "demo:item/ruby_sword"
                      }
                    }
                    """);
            putUtf8(zos, "assets/demo/models/item/ruby_sword.json", """
                    {
                      "parent": "minecraft:item/handheld",
                      "textures": {
                        "layer0": "demo:item/ruby_sword"
                      }
                    }
                    """);
            putUtf8(zos, "assets/demo/items/obsidian_crate.json", """
                    {
                      "model": {
                        "type": "minecraft:model",
                        "model": "demo:block/obsidian_crate"
                      }
                    }
                    """);
            putUtf8(zos, "assets/demo/models/block/obsidian_crate.json", """
                    {
                      "parent": "minecraft:block/cube_all",
                      "textures": {
                        "all": "demo:block/obsidian_crate"
                      }
                    }
                    """);
        }

        CraftEnginePackScanner scanner = new CraftEnginePackScanner();
        scanner.scanGenerated(null, packZip);

        // Space advance + measured bitmap PNG advance extracted accurately
        assertEquals(13.0F, scanner.advance(0xE900), 0.01F);
        assertEquals(6.0F, scanner.advance(0xE901), 0.01F);

        // Custom item & block primary texture sprites extracted automatically
        assertEquals(2, scanner.cachedItemSpriteCount());
        SpriteRef sword = scanner.findItemSprite("demo:ruby_sword");
        assertNotNull(sword);
        assertEquals(SpriteRef.ATLAS_ITEMS, sword.atlas());
        assertEquals(Key.key("demo:item/ruby_sword"), sword.sprite());

        SpriteRef crate = scanner.findItemSprite("demo:obsidian_crate");
        assertNotNull(crate);
        assertEquals(SpriteRef.ATLAS_BLOCKS, crate.atlas());
        assertEquals(Key.key("demo:block/obsidian_crate"), crate.sprite());

        // Clear resets caches cleanly on CraftEngine disable
        scanner.clear();
        assertEquals(0, scanner.cachedItemSpriteCount());
        assertNull(scanner.findItemSprite("demo:ruby_sword"));
        assertEquals(0.0F, scanner.advance(0xE900), 0.01F);

        // CanvasService integrates seamlessly with CraftEnginePackScanner as FontMetricsProvider
        try (CanvasService canvas = new CanvasService(SpaceFont.DEFAULT_NAMESPACE, 16, tempDir.resolve("out"), null, null)) {
            assertTrue(canvas.ensurePackWritten());
            scanner.scanZip(packZip);
            try (var ignored = canvas.registerFontMetricsProvider(scanner)) {
                assertEquals(13, canvas.metrics().charWidth(0xE900));
                assertEquals(6, canvas.metrics().charWidth(0xE901));
            }
        }
    }

    private static void putUtf8(ZipOutputStream zos, String path, String content) throws Exception {
        putBytes(zos, path, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void putBytes(ZipOutputStream zos, String path, byte[] bytes) throws Exception {
        zos.putNextEntry(new ZipEntry(path));
        zos.write(bytes);
        zos.closeEntry();
    }
}
