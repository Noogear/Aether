package com.aether.gameplay.protection;

import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/** Immutable verdict returned by {@link ProtectionService}. */
public record ProtectionVerdict(boolean allowed, String providerId, @Nullable Component reason) {

    public static final ProtectionVerdict DEFAULT_ALLOW = new ProtectionVerdict(true, "default", null);
    public static final ProtectionVerdict EVENT_PROBE_ALLOW = new ProtectionVerdict(true, "bukkit-probe", null);
    public static final ProtectionVerdict EVENT_PROBE_DENY = new ProtectionVerdict(false, "bukkit-probe", null);

    public ProtectionVerdict {
        Objects.requireNonNull(providerId, "providerId");
    }

    public static ProtectionVerdict allowed(String providerId) {
        return new ProtectionVerdict(true, providerId, null);
    }

    public static ProtectionVerdict denied(String providerId, @Nullable Component reason) {
        return new ProtectionVerdict(false, providerId, reason);
    }
}
