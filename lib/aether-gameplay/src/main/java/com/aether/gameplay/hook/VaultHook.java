package com.aether.gameplay.hook;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.ExternalHooks;
import com.aether.gameplay.economy.EconomyLedgerService;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * Classloader-safe soft-hook entry point for Vault.
 * Never loads {@code net.milkbowl.vault.*} bytecode unless Vault is confirmed enabled at runtime.
 */
public final class VaultHook {

    private VaultHook() {}

    public static ResourceScope.@Nullable Registration installIfPresent(
            Plugin owner,
            EconomyLedgerService ledger,
            ResourceScope scope
    ) {
        if (!ExternalHooks.VAULT.isEnabled()) {
            return null;
        }
        return VaultEconomyBridge.install(owner, ledger, scope);
    }
}
