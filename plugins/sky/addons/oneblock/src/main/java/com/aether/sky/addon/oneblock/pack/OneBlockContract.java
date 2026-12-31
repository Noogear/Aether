package com.aether.sky.addon.oneblock.pack;

import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.text;

/** A paid trial owns the accepted documents through settlement, even after an offline pack replacement. */
public final class OneBlockContract {
    private static final int LIMIT = 3_000_000;
    private final ArrayDeque<OneBlockPack> recent = new ArrayDeque<>();

    public static byte[] encode(List<Map<String, Object>> documents) {
        var root = YamlSection.EMPTY.withEntries(Map.of("documents", documents));
        return YamlSync.compressedSnapshot(root, LIMIT);
    }

    public static byte[] wrap(String preset, byte[] compressed) {
        byte[] id = preset.getBytes(StandardCharsets.UTF_8);
        if (id.length < 1 || id.length > 320) throw new IllegalArgumentException("无效的挑战预设长度");
        return ByteBuffer.allocate(4 + id.length + compressed.length).putInt(id.length).put(id).put(compressed).array();
    }

    public OneBlockPack resolve(byte @Nullable [] data, OneBlockPack current) {
        if (data == null || Arrays.equals(data, current.contract)) return current;
        synchronized (recent) {
            var cached = find(data);
            if (cached != null) return cached;
        }
        var restored = decode(data);
        synchronized (recent) {
            var cached = find(data);
            if (cached != null) return cached;
            if (recent.size() == 4) recent.removeLast();
            recent.addFirst(restored);
            return restored;
        }
    }

    private @Nullable OneBlockPack find(byte[] data) {
        var it = recent.iterator();
        while (it.hasNext()) {
            var pack = it.next();
            if (Arrays.equals(data, pack.contract)) {
                it.remove();
                recent.addFirst(pack);
                return pack;
            }
        }
        return null;
    }

    private static OneBlockPack decode(byte[] data) {
        if (data.length < Integer.BYTES) throw new IllegalStateException("挑战契约缺少长度字段");
        var input = ByteBuffer.wrap(data);
        int length = input.getInt();
        if (length < 1 || length > 320 || length > input.remaining()) throw new IllegalStateException("损坏的挑战契约");
        String preset = new String(data, 4, length, StandardCharsets.UTF_8);
        return rebuild(preset, YamlSync.restoreSnapshot(data, Integer.BYTES + length, LIMIT), data);
    }

    private static OneBlockPack rebuild(String id, YamlSection root, byte[] data) {
        var catalog = new OneBlockCatalog();
        for (var doc : root.sectionList("documents")) {
            catalog.add(text(doc, "namespace"), text(doc, "group"), doc.section("body"));
        }
        return catalog.recover(id, data);
    }
}
