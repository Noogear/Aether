package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/** Expected rejection whose message is rendered for the recipient at the UI boundary. */
@ThreadSafe
public final class SkyProblem extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final transient Object[] values;

    public SkyProblem(String key, Object... values) {
        super(Objects.requireNonNull(key, "key"));
        this.values = values.clone();
    }

    @Override
    public synchronized Throwable fillInStackTrace() { return this; }

    public String key() { return getMessage(); }
    public Object[] values() { return values.clone(); }

    public String describe(SkyService sky, @Nullable Player player) {
        return sky.text(player, getMessage(), values);
    }
}
