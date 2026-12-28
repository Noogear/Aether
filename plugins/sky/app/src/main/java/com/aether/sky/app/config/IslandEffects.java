package com.aether.sky.app.config;

import com.aether.core.config.YamlCodec;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.SessionRegistry;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Particle;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Effects are decoded once per reload. All particle bursts share the platform budget. */
public final class IslandEffects {
    /** Player-visible milestones. Missing entries are silent. */
    public enum Cue { CREATE, RESET, WARMUP, TELEPORT, CANCEL, RESCUE, DENY, RESIZE, DANGER }

    private record Effect(@Nullable Sound sound, ParticleFx.@Nullable ParticleSpec particle, ParticleFx.BurstStyle style) {
        static Effect of(String sound, float volume, float pitch, String particle, int count, float radius, float speed) {
            Sound tone = sound.isBlank() ? null : Sound.sound(Key.key(sound), Sound.Source.PLAYER, volume, pitch);
            Particle type = particle.isBlank() ? null : Particle.valueOf(particle.toUpperCase(Locale.ROOT));
            if (type != null && type.getDataType() != Void.class) throw new IllegalArgumentException("Particle requires data " + particle);
            return new Effect(tone, type == null ? null : new ParticleFx.ParticleSpec(type, null, 16),
                    new ParticleFx.BurstStyle(count, radius, radius, radius, speed));
        }
    }

    private static final YamlCodec<Effect> EFFECT = YamlCodec.record(
            YamlCodec.STRING.optional("sound", ""), YamlCodec.floatRange(0f, 4f).optional("volume", 0.7f),
            YamlCodec.floatRange(0.5f, 2f).optional("pitch", 1f), YamlCodec.STRING.optional("particle", ""),
            YamlCodec.intRange(1, 64).optional("count", 12), YamlCodec.floatRange(0f, 4f).optional("spread", 0.5f),
            YamlCodec.floatRange(0f, 2f).optional("speed", 0.05f), Effect::of);
    static final YamlCodec<IslandEffects> CODEC = YamlCodec.mapOf(EFFECT).flatMap((rules, node, errors) -> {
        try {
            return new IslandEffects(rules);
        } catch (IllegalArgumentException invalid) {
            errors.error(node.span(), node.path(), invalid.getMessage());
            return null;
        }
    });
    static final IslandEffects EMPTY = new IslandEffects(Map.of());

    private final EnumMap<Cue, Effect> effects = new EnumMap<>(Cue.class);

    private IslandEffects(Map<String, Effect> input) {
        input.forEach((key, effect) -> effects.put(Cue.valueOf(key.toUpperCase(Locale.ROOT)), effect));
    }

    public void play(AetherPlugin plugin, UUID id, Cue cue) {
        var session = plugin.get(SessionRegistry.class).find(id);
        if (session != null && session.onlinePlayer() != null) play(plugin, session.onlinePlayer(), cue);
    }

    public void play(AetherPlugin plugin, Player player, Cue cue) {
        Effect effect = effects.get(cue);
        if (effect == null) return;
        var scheduler = plugin.scheduler();
        if (scheduler.isOnEntityThread(player)) emit(plugin, player, effect);
        else scheduler.runOnEntity(player, () -> emit(plugin, player, effect), null);
    }

    private static void emit(AetherPlugin plugin, Player player, Effect effect) {
        if (effect.sound != null) player.playSound(effect.sound);
        if (effect.particle != null) plugin.get(ParticleFx.class).burstAsync(player.getWorld(),
                player.getX(), player.getY() + 1, player.getZ(), effect.particle, effect.style);
    }
}
