package com.aether.sky.app.storage;

import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.domain.TriStateBitSet;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;

import static java.nio.charset.StandardCharsets.UTF_8;

/** One island's editable templates. World ordinals belong to this record only. */
public final class IslandTemplateCodec {
    private static final int VERSION = 1;
    private static final int ABSENT = 0xffff;
    private static final int MAX_BYTES = 64 * 1024 * 1024; // TableArchive field limit

    private IslandTemplateCodec() {}

    public static byte[] encode(Map<String, PermissionTemplate> templates) {
        var keys = new TreeSet<String>();
        for (var template : templates.values()) keys.addAll(template.worlds().keySet());
        var worlds = keys.toArray(String[]::new);
        if (templates.size() > PermissionTemplate.MAX_COUNT || worlds.length > 0xffff) {
            throw new IllegalArgumentException("Too many templates or worlds");
        }
        var ids = templates.keySet().toArray(String[]::new);
        Arrays.sort(ids);
        var strings = new byte[worlds.length + 2 * ids.length][];
        int cursor = 0;
        for (var world : worlds) {
            checkWorld(world);
            strings[cursor++] = world.getBytes(UTF_8);
        }
        // Header, length-prefixed strings, then priority and one bit length per layer.
        long size = 4L + strings.length + ids.length * (4L + worlds.length * 2L);
        for (var id : ids) {
            var template = templates.get(id);
            strings[cursor++] = id.getBytes(UTF_8);
            strings[cursor++] = template.name().equals(id) ? null : template.name().getBytes(UTF_8);
            size += template.bits().encodedSize();
            for (var layer : template.worlds().values()) size += layer.encodedSize();
        }
        for (var value : strings) if (value != null) size += value.length;
        if (size > MAX_BYTES) throw new IllegalArgumentException("Templates exceed archive field limit");
        return write(templates, ids, worlds, strings, ByteBuffer.allocate((int) size));
    }

    private static byte[] write(Map<String, PermissionTemplate> templates, String[] ids, String[] worlds,
                                byte[][] strings, ByteBuffer out) {
        out.put((byte) VERSION).putShort((short) worlds.length);
        int cursor = 0;
        for (int i = 0; i < worlds.length; i++) putString(out, strings[cursor++]);
        out.put((byte) ids.length);
        for (var id : ids) {
            putString(out, strings[cursor++]);
            var display = strings[cursor++];
            if (display == null) out.put((byte) 0);
            else putString(out, display);
            var template = templates.get(id);
            out.putShort((short) template.priority());
            writeBits(out, template.bits());
            for (var world : worlds) {
                var layer = template.worlds().get(world);
                if (layer == null) out.putShort((short) ABSENT);
                else writeBits(out, layer);
            }
        }
        return out.array();
    }

    public static Map<String, PermissionTemplate> decode(byte[] bytes) {
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Oversized island templates");
        var in = ByteBuffer.wrap(bytes);
        try {
            if (in.get() != VERSION) throw new IllegalArgumentException("Unknown template format");
            int size = Short.toUnsignedInt(in.getShort());
            if (size > in.remaining() / 2) throw new IllegalArgumentException("Truncated world dictionary");
            String[] worlds = new String[size];
            for (int i = 0; i < size; i++) {
                worlds[i] = readString(in);
                checkWorld(worlds[i]);
                if (i > 0 && worlds[i - 1].compareTo(worlds[i]) >= 0) throw new IllegalArgumentException("Invalid world order");
            }
            int count = Byte.toUnsignedInt(in.get());
            if (count > PermissionTemplate.MAX_COUNT) throw new IllegalArgumentException("Too many templates");
            var templates = HashMap.<String, PermissionTemplate>newHashMap(count);
            String previous = "";
            for (int i = 0; i < count; i++) {
                String id = readString(in);
                if (id.compareTo(previous) <= 0) throw new IllegalArgumentException("Invalid template order");
                templates.put(id, readTemplate(in, worlds, id));
                previous = id;
            }
            if (in.hasRemaining()) throw new IllegalArgumentException("Trailing template data");
            return templates;
        } catch (BufferUnderflowException ex) {
            throw new IllegalArgumentException("Truncated template data", ex);
        }
    }

    private static PermissionTemplate readTemplate(ByteBuffer in, String[] worlds, String id) {
        String name = readString(in);
        int priority = Short.toUnsignedInt(in.getShort());
        var bits = TriStateBitSet.decode(in, Short.toUnsignedInt(in.getShort()));
        var layers = new HashMap<String, TriStateBitSet>();
        for (var world : worlds) {
            int length = Short.toUnsignedInt(in.getShort());
            if (length != ABSENT) layers.put(world, TriStateBitSet.decode(in, length));
        }
        return new PermissionTemplate(name.isEmpty() ? id : name, priority, bits, layers);
    }

    private static void checkWorld(String key) {
        if (!PermissionTemplate.validWorldKey(key)) throw new IllegalArgumentException("Invalid template world key");
    }

    private static void writeBits(ByteBuffer out, TriStateBitSet bits) {
        out.putShort((short) bits.encodedSize());
        bits.writeTo(out);
    }

    private static void putString(ByteBuffer out, byte[] bytes) {
        if (bytes.length > 255) throw new IllegalArgumentException("Oversized template string");
        out.put((byte) bytes.length).put(bytes);
    }

    private static String readString(ByteBuffer in) {
        int length = Byte.toUnsignedInt(in.get());
        if (length > in.remaining()) throw new BufferUnderflowException();
        var result = new String(in.array(), in.position(), length, UTF_8);
        in.position(in.position() + length);
        return result;
    }
}
