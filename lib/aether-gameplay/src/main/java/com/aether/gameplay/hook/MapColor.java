package com.aether.gameplay.hook;

/** Immutable RGBA color model for {@link MapMarkerSpec} (zero third-party map API leakage). */
public record MapColor(int red, int green, int blue, float alpha) {

    public MapColor {
        if (red < 0 || red > 255 || green < 0 || green > 255 || blue < 0 || blue > 255) {
            throw new IllegalArgumentException("RGB channels must be 0..255: (" + red + "," + green + "," + blue + ")");
        }
        if (!Float.isFinite(alpha) || alpha < 0.0F || alpha > 1.0F) {
            throw new IllegalArgumentException("Alpha must be 0.0..1.0: " + alpha);
        }
    }

    public static MapColor ofRgb(int rgb) {
        return new MapColor((rgb >>> 16) & 0xFF, (rgb >>> 8) & 0xFF, rgb & 0xFF, 1.0F);
    }

    public static MapColor ofRgba(int rgb, float alpha) {
        return new MapColor((rgb >>> 16) & 0xFF, (rgb >>> 8) & 0xFF, rgb & 0xFF, alpha);
    }
}
