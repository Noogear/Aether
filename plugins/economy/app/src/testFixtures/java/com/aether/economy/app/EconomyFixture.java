package com.aether.economy.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.EconomyLedgerService;

/** 通过公开 SPI 向跨模块重启测试提供真实账本，内部实现仅在经济模块中可见。 */
public final class EconomyFixture {
    private EconomyFixture() {}

    public static EconomyLedgerService open(ResourceScope scope, DatabasePool pool, BackgroundIoExecutor io, CurrencyRegistry currencies) {
        EconomySchema.initialize(pool);
        return scope.own(new MemoryBackedLedger(() -> currencies, pool, io, ex -> { throw new AssertionError(ex); }));
    }
}
