package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import static com.aether.sky.addon.oneblock.OneBlockContent.text;

/** A paid trial owns the accepted documents through settlement, even after an offline pack replacement. */
final class OneBlockContract {
    private static final int LIMIT = 3_000_000;
    private final ArrayDeque<OneBlockPack> recent = new ArrayDeque<>();

    static byte[] encode(List<Map<String, Object>> documents) {
        var root = YamlSection.EMPTY.withEntries(Map.of("documents", documents));
        var yaml = YamlSync.snapshot(root).getBytes(StandardCharsets.UTF_8);
        if (yaml.length > LIMIT) throw new IllegalArgumentException("挑战配置快照超过 " + LIMIT + " 字节");
        var buffer = new ByteArrayOutputStream();
        try (var stream = new DeflaterOutputStream(buffer)) {
            stream.write(yaml);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return buffer.toByteArray();
    }

    static byte[] wrap(String preset, byte[] compressed) {
        byte[] id = preset.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(4 + id.length + compressed.length).putInt(id.length).put(id).put(compressed).array();
    }

    OneBlockPack resolve(byte @Nullable [] data, OneBlockPack current) {
        if (data == null || Arrays.equals(data, current.contract)) return current;
        synchronized (recent) {
            for (var candidate : recent) if (Arrays.equals(data, candidate.contract)) return candidate;
        }
        var restored = decode(data);
        synchronized (recent) {
            if (recent.size() == 4) recent.removeLast();
            recent.addFirst(restored);
        }
        return restored;
    }

    private static OneBlockPack decode(byte[] data) {
        if (data.length < Integer.BYTES) throw new IllegalStateException("挑战契约缺少长度字段");
        var input = ByteBuffer.wrap(data);
        int length = input.getInt();
        if (length < 1 || length > 320 || length > input.remaining()) throw new IllegalStateException("损坏的挑战契约");
        String preset = new String(data, 4, length, StandardCharsets.UTF_8);
        try (var stream = new InflaterInputStream(new ByteArrayInputStream(data, 4 + length, data.length - 4 - length))) {
            byte[] yaml = stream.readNBytes(LIMIT + 1);
            if (yaml.length > LIMIT) throw new IllegalStateException("挑战契约超出上限");
            return rebuild(preset, YamlLoader.parseString(new String(yaml, StandardCharsets.UTF_8)), data);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static OneBlockPack rebuild(String id, YamlSection root, byte[] data) {
        var catalog = new OneBlockCatalog();
        for (var doc : root.sectionList("documents")) {
            catalog.add(text(doc, "namespace"), text(doc, "group"), doc.section("body"));
        }
        return catalog.recover(id, data);
    }
}
