package com.aether.engine.fx;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.potion.PotionEffect;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;

/** Headless-safe potion buff payload resolved lazily against Paper's MOB_EFFECT registry. */
public record PotionSpec(Key effectKey, int durationTicks, int amplifier, boolean ambient, boolean particles, boolean icon) {
    public PotionSpec {
        Objects.requireNonNull(effectKey, "effectKey");
        if (durationTicks < 1 || amplifier < 0) {
            throw new IllegalArgumentException("Invalid potion buff parameters");
        }
    }

    public static final YamlCodec<PotionSpec> CODEC = PotionSpec::decode;

    /** Returns null if the server or the registered effect is unavailable. */
    public @Nullable PotionEffect resolve() {
        if (Bukkit.getServer() == null) return null;
        var type = RegistryAccess.registryAccess().getRegistry(RegistryKey.MOB_EFFECT).get(effectKey);
        return type == null ? null : new PotionEffect(type, durationTicks, amplifier, ambient, particles, icon);
    }

    private static boolean knownEffect(Key key) {
        if (Bukkit.getServer() == null) return key.namespace().equals("minecraft") && BuiltinEffects.KEYS.contains(key.value());
        return RegistryAccess.registryAccess()
                .getRegistry(RegistryKey.MOB_EFFECT).get(key) != null;
    }

    private static @Nullable PotionSpec decode(YamlNode item, ConfigDiagnostics diag) {
        if (!(item instanceof YamlNode.Mapping m)) {
            diag.error(item.span(), item.path(), "Potion entry must be a mapping");
            return null;
        }

        YamlFieldReader er = m.reader(diag);
        String rawType = er.req("type", YamlCodec.NON_BLANK_STRING);
        int duration = er.opt("duration-ticks", YamlCodec.intRange(1, 72_000), 200);
        int amp = er.opt("amplifier", YamlCodec.intRange(0, 10), 0);
        boolean ambient = er.opt("ambient", YamlCodec.BOOL, true);
        boolean particles = er.opt("particles", YamlCodec.BOOL, true);
        boolean icon = er.opt("icon", YamlCodec.BOOL, true);
        er.rejectUnknownKeys();
        if (rawType == null) return null;
        String normalized = rawType.strip().toLowerCase(Locale.ROOT);
        if (!normalized.contains(":")) normalized = "minecraft:" + normalized;
        Key key = Key.parseable(normalized) ? Key.key(normalized) : null;
        if (key == null || !knownEffect(key)) {
            diag.error(m.spanOf("type"), m.fullPath("type"), "Invalid potion effect key: " + rawType);
            return null;
        }
        return new PotionSpec(key, duration, amp, ambient, particles, icon);
    }
}
