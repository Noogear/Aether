package com.aether.engine.ui.view.canvas;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Fallback binary-decomposed Minecraft {@code space} font provider shifting the horizontal text
 * cursor by {@code [-2047, +2047]} pixels using 22 private-use code points ({@code U+E100..U+E115}).
 */
@ThreadSafe
public final class SpaceFont implements CanvasProviders.OffsetProvider {

    /** Default font namespace used when no external offset provider is registered. */
    public static final String DEFAULT_NAMESPACE = "aether_dialog";
    /** Default Adventure font key ({@code aether_dialog:space}). */
    public static final Key DEFAULT_FONT = font(DEFAULT_NAMESPACE);

    private static final char START = '\uE100';
    private static final int POWERS = 11;
    private static final int MAX = (1 << POWERS) - 1;

    private final Key font;
    private final AtomicReferenceArray<Component> cache = new AtomicReferenceArray<>(2 * MAX + 1);

    public SpaceFont(Key font) {
        this.font = Objects.requireNonNull(font, "font");
    }

    /** Returns the Adventure font key {@code <namespace>:space}. */
    public static Key font(String namespace) {
        return Key.key(Objects.requireNonNull(namespace, "namespace"), "space");
    }

    /** Returns the relative resource-pack JSON path for this space font. */
    public static String assetPath(String namespace) {
        return "assets/" + Objects.requireNonNull(namespace, "namespace") + "/font/space.json";
    }

    /** Returns the Adventure font key targeted by this instance. */
    public Key font() {
        return font;
    }

    @Override
    public Component move(int pixels) {
        if (pixels == 0) return Component.empty();
        if (pixels < -MAX || pixels > MAX) {
            throw new IllegalArgumentException("Canvas horizontal offset exceeds " + MAX + ": " + pixels);
        }
        int index = pixels + MAX;
        Component cached = cache.get(index);
        if (cached != null) return cached;
        int sign = pixels < 0 ? POWERS : 0;
        int remaining = Math.abs(pixels);
        StringBuilder chars = new StringBuilder(Integer.bitCount(remaining));
        while (remaining != 0) {
            int bit = Integer.numberOfTrailingZeros(remaining);
            chars.append((char) (START + sign + bit));
            remaining &= remaining - 1;
        }
        Component built = Component.text(chars.toString())
                .font(font)
                .decoration(TextDecoration.BOLD, false);
        Component prev = cache.compareAndExchange(index, null, built);
        return prev != null ? prev : built;
    }

    /** Generates the Minecraft resource-pack {@code space.json} font definition bytes. */
    public static byte[] assetBytes() {
        StringBuilder json = new StringBuilder(512);
        json.append("{\"providers\":[{\"type\":\"space\",\"advances\":{");
        for (int i = 0; i < POWERS; i++) {
            if (i > 0) json.append(',');
            appendEntry(json, (char) (START + i), 1 << i);
            json.append(',');
            appendEntry(json, (char) (START + POWERS + i), -(1 << i));
        }
        json.append("}}]}");
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendEntry(StringBuilder sb, char ch, int advance) {
        sb.append("\"\\u");
        String hex = Integer.toHexString(ch);
        for (int pad = hex.length(); pad < 4; pad++) sb.append('0');
        sb.append(hex).append("\":").append(advance);
    }
}
