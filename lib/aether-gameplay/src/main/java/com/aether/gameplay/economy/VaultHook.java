package com.aether.gameplay.economy;

import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.integration.SoftPluginBinder;
import org.bukkit.plugin.Plugin;

import java.util.Objects;

/**
 * Classloader-safe soft-hook entry point for Vault.
 * Registers the {@link EconomyLedgerService} Vault bridge immediately if Vault is enabled or on
 * deferred Vault enable, and cleanly unregisters on disable or {@code scope} teardown.
 */
public final class VaultHook {

    private VaultHook() {}

    public static ResourceScope.Registration install(
            Plugin owner,
            EconomyLedgerService ledger,
            ResourceScope scope
    ) {
        Objects.requireNonNull(ledger, "ledger");
        return SoftPluginBinder.bindScoped(
                owner,
                SoftPluginBinder.VAULT,
                () -> VaultEconomyBridge.attach(owner, ledger),
                scope
        );
    }
}
