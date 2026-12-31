package com.aether.engine.fx;

import com.aether.core.math.FloatRange;
import com.aether.core.math.SeedMath;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/** Adventure sound with independent volume and pitch rolls, cached when both are fixed. */
public final class SoundSpec {
    private final Key key;
    private final Sound.Source source;
    private final FloatRange volume;
    private final FloatRange pitch;
    private final @Nullable Sound cached;

    public SoundSpec(Key key, Sound.Source source, FloatRange volume, FloatRange pitch) {
        this.key = Objects.requireNonNull(key, "key");
        this.source = Objects.requireNonNull(source, "source");
        this.volume = volume;
        this.pitch = pitch;
        cached = volume.isFixed() && pitch.isFixed() ? Sound.sound(key, source, volume.min(), pitch.min()) : null;
    }

    public Sound.Source source() { return source; }
    public @Nullable Sound cached() { return cached; }

    public Sound resolve(long seed) {
        if (cached != null) return cached;
        float vol = volume.sample(seed);
        float pit = pitch.sample(SeedMath.mix(seed ^ 0x9E3779B97F4A7C15L));
        return Sound.sound(key, source, vol, pit);
    }
}
