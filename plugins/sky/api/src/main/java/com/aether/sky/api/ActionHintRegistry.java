package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import org.bukkit.entity.Player;

import java.util.Set;
import java.util.function.BiFunction;

/** Cheap, advisory previews. Providers run on the viewer's thread and must never load storage. */
@ThreadSafe
public final class ActionHintRegistry {
    public static final String SET_WARP = "set_warp";
    public static final String SET_HOME = "set_home";
    public static final String SNAPSHOT = "snapshot";
    public static final String RESET = "reset";

    /** Display values for one invocation, independent of the authoritative commit checks. */
    public record Hint(long costMinor, long remainingMillis, boolean eligible) {
        public Hint {
            if (costMinor < 0 || remainingMillis < 0) throw new IllegalArgumentException("Invalid action preview");
        }
    }

    private final AetherRegistry<BiFunction<Player, Island, Hint>> providers = AetherRegistry.create("sky_action_hints");

    public Registration register(String id, BiFunction<Player, Island, Hint> provider) {
        return providers.register(id, provider);
    }
    public Set<String> actions() { return providers.primaryKeyPaths(); }
    public Hint preview(String id, Player player, Island island) {
        var provider = providers.find(id);
        if (provider == null) throw new SkyProblem("errors.invalid");
        return provider.apply(player, island);
    }
}
