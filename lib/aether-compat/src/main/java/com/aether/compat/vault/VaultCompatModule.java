package com.aether.compat.vault;

import com.aether.compat.binder.AbstractSoftCompatModule;
import com.aether.compat.binder.CompatContext;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.EconomyLedgerService;

/**
 * Classloader-isolated compatibility module registering the active {@link EconomyLedgerService}
 * with Vault whenever both Vault and an economy ledger service are present.
 */
@ThreadSafe
public final class VaultCompatModule extends AbstractSoftCompatModule {

    /** Canonical Bukkit plugin name for Vault. */
    public static final String PLUGIN_NAME = "Vault";

    /** Creates the Vault compatibility module. */
    public VaultCompatModule() {
        super(PLUGIN_NAME);
    }

    @Override
    protected ResourceScope.Registration attach(CompatContext ctx) {
        return ctx.rootContainer().watchService(
                EconomyLedgerService.class,
                ledger -> VaultEconomyBridge.attach(ctx.hostPlugin(), ledger)
        );
    }
}
