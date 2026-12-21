package com.aether.engine.scene;

import org.bukkit.entity.Display;
import org.jspecify.annotations.Nullable;

/**
 * Immutable MC 26.3 Display visual extras shared by {@link SceneSpec.TextNode},
 * {@link SceneSpec.ItemNode}, and {@link SceneSpec.BlockNode}: brightness override, shadow,
 * frustum culling box, glowing outline/color override, and transformation interpolation delay.
 */
public record DisplayStyle(
        Display.@Nullable Brightness brightness,
        float shadowRadius,
        float shadowStrength,
        float width,
        float height,
        int glowColorOverride,
        boolean glowing,
        int interpolationDelay
) {
    /** Vanilla sentinel indicating no custom glow outline color override. */
    public static final int NO_GLOW_COLOR = -1;
    /** Maximum vanilla block/sky light level (15, 15). */
    public static final Display.Brightness FULL_BRIGHT = new Display.Brightness(15, 15);
    /** Vanilla defaults emitting zero extra metadata entries at spawn. */
    public static final DisplayStyle DEFAULT = new DisplayStyle(null, 0.0F, 1.0F, 0.0F, 0.0F, NO_GLOW_COLOR, false, 0);

    public DisplayStyle {
        shadowRadius = Math.max(0.0F, shadowRadius);
        shadowStrength = Math.max(0.0F, shadowStrength);
        width = Math.max(0.0F, width);
        height = Math.max(0.0F, height);
        interpolationDelay = Math.max(0, interpolationDelay);
    }

    public DisplayStyle withBrightness(Display.@Nullable Brightness nextBrightness) {
        return new DisplayStyle(nextBrightness, shadowRadius, shadowStrength, width, height, glowColorOverride, glowing, interpolationDelay);
    }

    public DisplayStyle withBrightness(int blockLight, int skyLight) {
        return withBrightness(new Display.Brightness(clampLight(blockLight), clampLight(skyLight)));
    }

    public DisplayStyle withFullBright() {
        return withBrightness(FULL_BRIGHT);
    }

    public DisplayStyle withShadow(float nextRadius, float nextStrength) {
        return new DisplayStyle(brightness, nextRadius, nextStrength, width, height, glowColorOverride, glowing, interpolationDelay);
    }

    public DisplayStyle withCullingBox(float nextWidth, float nextHeight) {
        return new DisplayStyle(brightness, shadowRadius, shadowStrength, nextWidth, nextHeight, glowColorOverride, glowing, interpolationDelay);
    }

    public DisplayStyle withGlowing(boolean nextGlowing) {
        return new DisplayStyle(brightness, shadowRadius, shadowStrength, width, height, glowColorOverride, nextGlowing, interpolationDelay);
    }

    public DisplayStyle withGlowColor(int nextGlowColorOverride) {
        return new DisplayStyle(brightness, shadowRadius, shadowStrength, width, height, nextGlowColorOverride, glowing, interpolationDelay);
    }

    public DisplayStyle withInterpolationDelay(int nextDelayTicks) {
        return new DisplayStyle(brightness, shadowRadius, shadowStrength, width, height, glowColorOverride, glowing, nextDelayTicks);
    }

    public boolean hasCustomVisuals() {
        return brightness != null
                || Float.compare(shadowRadius, 0.0F) != 0
                || Float.compare(shadowStrength, 1.0F) != 0
                || Float.compare(width, 0.0F) != 0
                || Float.compare(height, 0.0F) != 0
                || glowColorOverride != NO_GLOW_COLOR
                || glowing;
    }

    private static int clampLight(int level) {
        return Math.max(0, Math.min(15, level));
    }
}
