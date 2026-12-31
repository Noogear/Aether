package com.aether.engine.fx;

import com.aether.core.config.YamlLoader;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class YamlFxCodecTest {
    private static final YamlFxCodec CODEC = new YamlFxCodec(24, 12, 0.4F, 0.05F, 0.9F, 1.0F);

    @Test
    void fixedSoundIsReusedAndHeadlessMaterialsSurviveRadiusChanges() {
        var result = CODEC.decodeOrThrow(YamlLoader.parseString("""
                particle: {type: minecraft:block, data: {block: STONE}, offset: {y: 0.75}}
                sound: {type: custom:ding, source: player}
                """));
        var burst = result.particle().withViewRadius(32);
        assertEquals(Material.STONE, burst.deferredMaterial());
        assertEquals(32, burst.resolvedSpec().viewRadius());
        assertEquals(0.75F, burst.style().spreadY());
        assertSame(result.sound().resolve(42), result.sound().resolve(51));
        assertEquals(Sound.Source.PLAYER, result.sound().source());
        assertNull(YamlFxCodec.simpleParticle("", 16));
        assertEquals(Particle.FLAME, YamlFxCodec.simpleParticle("minecraft:flame", 16).particle());
        assertThrows(IllegalArgumentException.class, () -> YamlFxCodec.simpleParticle("dust", 16));
    }

    @Test
    void generatedPotionKeysRoundTripWithoutARegistry() {
        assertTrue(BuiltinEffects.KEYS.contains("breath_of_the_nautilus"));
        for (String key : BuiltinEffects.KEYS) {
            var potion = PotionSpec.CODEC.decodeOrThrow(YamlLoader.parseString("type: minecraft:" + key));
            assertEquals(key, potion.effectKey().value());
        }
        for (var bad : List.of("type: custom:haste", "type: haste\nduration_ticks: 4")) {
            assertThrows(IllegalArgumentException.class, () -> PotionSpec.CODEC.decodeOrThrow(YamlLoader.parseString(bad)));
        }
    }

    @Test
    void registryFreeValidationPreservesPotionFlagsAndRejectsInvalidPayloads() {
        var potion = PotionSpec.CODEC.decodeOrThrow(YamlLoader.parseString("""
                type: haste
                duration-ticks: 60
                amplifier: 2
                ambient: false
                particles: false
                icon: true
                """));
        assertEquals("minecraft:haste", potion.effectKey().asString());
        assertEquals(60, potion.durationTicks());
        assertEquals(2, potion.amplifier());
        assertFalse(potion.ambient());
        assertFalse(potion.particles());
        assertTrue(potion.icon());
        assertNull(potion.resolve());
        assertThrows(IllegalArgumentException.class, () -> PotionSpec.CODEC.decodeOrThrow(YamlLoader.parseString("type: bad")));
        var mobs = YamlLoader.parseString("mob: minecraft:zombie\nbad: player");
        assertEquals(EntityType.ZOMBIE, YamlFxCodec.SPAWNABLE_ENTITY.decodeOrThrow(mobs.node("mob")));
        assertThrows(IllegalArgumentException.class, () -> YamlFxCodec.SPAWNABLE_ENTITY.decodeOrThrow(mobs.node("bad")));
        for (var bad : List.of("particle: {type: flame, data: {}}", "particle: {type: dust}",
                "particle: {type: dust, data: {color: '#123456', delay: 1}}",
                "particle: {type: block, data: {block: air}}", "sound: {type: bell, source: PLAYER}",
                "sound: {type: bell, pitch: {min: 1, max: 0}}")) {
            assertThrows(IllegalArgumentException.class, () -> CODEC.decodeOrThrow(YamlLoader.parseString(bad)), bad);
        }
    }
}
