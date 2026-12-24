package com.aether.sky.api;

import com.aether.gameplay.economy.TransferResult;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Island treasury queries and atomic visitor fee settlement in minor currency units. */
public interface IslandBankService {
    CompletableFuture<Long> balance(UUID island);
    CompletableFuture<Integer> flushContributions();
    /** Returns the daily allowance used by a reversed treasury charge. */
    void expenseRefunded(UUID island, UUID actor, long amount, long chargedDayUtc);
    /** Applies an already debited visitor fee without charging the visitor again. */
    CompletableFuture<TransferResult> creditPrepaid(UUID operation, Island island, UUID visitor, long amount, int taxPpm);
    CompletableFuture<TransferResult> collect(UUID operation, Island island, UUID visitor, long amount, int taxPpm);
}
