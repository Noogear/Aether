package com.aether.compat.vault;

import com.aether.compat.binder.CompatContext;
import com.aether.compat.binder.CompatModule;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.gameplay.economy.EconomyLedgerService;

/**
 * Classloader-isolated compatibility module registering the active {@link EconomyLedgerService}
 * with Vault whenever both Vault and an economy ledger service are present.
 */
@ThreadSafe
public final class VaultCompatModule implements CompatModule {

    /** Canonical Bukkit plugin name for Vault. */
    public static final String PLUGIN_NAME = "Vault";

    /** Creates the Vault compatibility module. */
    public VaultCompatModule() {}

    @Override
    public String targetPluginName() {
        return PLUGIN_NAME;
    }

    @Override
    public ResourceScope.Registration install(CompatContext ctx) {
        return SoftPluginBinder.bindScoped(
                ctx.hostPlugin(),
                PLUGIN_NAME,
                () -> ctx.rootContainer().watchService(
                        EconomyLedgerService.class,
                        ledger -> VaultEconomyBridge.attach(ctx.hostPlugin(), ledger)
                ),
                ctx.scope()
        );
    }
}
