package com.aether.engine.text;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.object.ObjectContents;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable atlas-and-sprite coordinate pairing rendered natively by Minecraft 26.3 clients
 * via Adventure {@link ObjectContents#sprite(Key, Key)}.
 */
@ThreadSafe
public record SpriteRef(Key atlas, Key sprite) {

    /** Canonical Minecraft 26.3 item texture atlas key. */
    public static final Key ATLAS_ITEMS = Key.key("minecraft", "items");
    /** Canonical Minecraft 26.3 block texture atlas key. */
    public static final Key ATLAS_BLOCKS = Key.key("minecraft", "blocks");
    /** Canonical Minecraft 26.3 GUI texture atlas key. */
    public static final Key ATLAS_GUI = Key.key("minecraft", "gui");

    public SpriteRef {
        Objects.requireNonNull(atlas, "atlas");
        Objects.requireNonNull(sprite, "sprite");
    }

    /** Creates an {@link ObjectContents#sprite(Key, Key)} Adventure {@link Component}. */
    public Component toComponent() {
        return Component.object(ObjectContents.sprite(atlas, sprite));
    }

    /** Creates a {@link SpriteRef} from short or namespaced atlas and sprite identifiers. */
    public static SpriteRef of(String atlas, String sprite) {
        return new SpriteRef(parseKey(atlas), parseKey(sprite));
    }

    /**
     * Parses a compact sprite descriptor in {@code "<atlas>|<sprite>"} or {@code "<atlas>:<sprite>"}
     * form (e.g. {@code "items|item/diamond"} or {@code "minecraft:blocks|minecraft:block/stone"}).
     */
    public static @Nullable SpriteRef parse(String raw) {
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) return null;
        int pipe = trimmed.indexOf('|');
        if (pipe > 0 && pipe < trimmed.length() - 1) {
            Key a = tryParseKey(trimmed.substring(0, pipe).strip());
            Key s = tryParseKey(trimmed.substring(pipe + 1).strip());
            return (a != null && s != null) ? new SpriteRef(a, s) : null;
        }
        int colon = trimmed.indexOf(':');
        if (colon > 0 && colon < trimmed.length() - 1) {
            String left = trimmed.substring(0, colon).strip();
            String right = trimmed.substring(colon + 1).strip();
            if (right.indexOf('/') > 0) {
                Key a = tryParseKey(left);
                Key s = tryParseKey(right);
                return (a != null && s != null) ? new SpriteRef(a, s) : null;
            }
        }
        return null;
    }

    private static Key parseKey(String raw) {
        Key parsed = tryParseKey(raw);
        if (parsed == null) throw new IllegalArgumentException("Invalid resource key: " + raw);
        return parsed;
    }

    private static @Nullable Key tryParseKey(String raw) {
        if (raw.isEmpty()) return null;
        if (raw.indexOf(':') < 0) {
            return Key.parseable("minecraft:" + raw) ? Key.key("minecraft", raw) : null;
        }
        return Key.parseable(raw) ? Key.key(raw) : null;
    }
}
