package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.TransferResult;

import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Island treasury queries and atomic visitor fee settlement in minor currency units. */
@ThreadSafe
public interface IslandBankService {
    /** Returns the currency used by the island treasury. */
    CurrencyId currency();
    /** Returns the cached balance of the island treasury in minor units of {@link #currency()}. */
    long balance(UUID island);
    CompletableFuture<Integer> flushContributions();
    /** Returns the daily allowance used by a reversed treasury charge. */
    void expenseRefunded(UUID island, UUID actor, long amount, LocalDate chargedDayUtc);
    /** Applies an already debited visitor fee without charging the visitor again. */
    CompletableFuture<TransferResult> creditPrepaid(UUID operation, Island island, UUID visitor, long amount, int taxPpm);
}
