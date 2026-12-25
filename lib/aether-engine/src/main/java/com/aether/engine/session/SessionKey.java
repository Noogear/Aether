package com.aether.engine.session;

import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Strongly typed slot key indexing directly into an {@link AetherSession}'s backing slot array.
 *
 * @param <T> slot value type
 */
public final class SessionKey<T> {

    private final int slot;
    private final AssetKey id;
    private final @Nullable Function<AetherSession, T> initializer;
    private final @Nullable Consumer<T> onDetach;
    private final boolean resetOnWorldSwitch;

    SessionKey(
            int slot,
            AssetKey id,
            @Nullable Function<AetherSession, T> initializer,
            @Nullable Consumer<T> onDetach,
            boolean resetOnWorldSwitch
    ) {
        this.slot = slot;
        this.id = Objects.requireNonNull(id, "id");
        this.initializer = initializer;
        this.onDetach = onDetach;
        this.resetOnWorldSwitch = resetOnWorldSwitch;
    }

    public int slot() {
        return slot;
    }

    public AssetKey id() {
        return id;
    }

    public @Nullable Function<AetherSession, T> initializer() {
        return initializer;
    }

    public @Nullable Consumer<T> onDetach() {
        return onDetach;
    }

    public boolean resetOnWorldSwitch() {
        return resetOnWorldSwitch;
    }

    @Override
    public String toString() {
        return "SessionKey[" + id + ", slot=" + slot + "]";
    }
}
