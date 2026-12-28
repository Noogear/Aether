package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TxChannel;
import com.aether.gameplay.economy.TransferResult;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Island treasury queries and atomic visitor fee settlement in minor currency units. */
@ThreadSafe
public interface IslandBankService {
    /** Returns the currency used by the island treasury. */
    CurrencyId currency();
    /** Reads the treasury balance without blocking the caller on a cold account. */
    CompletableFuture<Long> balanceAsync(UUID island);
    /** Returns the maximum single expense minor amount {@code actor} can currently spend from {@code island}'s treasury. */
    CompletableFuture<Long> spendableAsync(UUID island, UUID actor);
    /** Persists a routed expense against its original durable transaction. */
    CompletableFuture<Integer> confirmExpense(TransferResult.Committed paid);
    /** Returns only the allowance consumed by this original charge. */
    CompletableFuture<Integer> expenseRefunded(UUID chargeId, UUID island, UUID actor, long amount);
    /** Immutable deletion terms retained through a restart, including the originally authorized destination. */
    record Liquidation(CurrencyId currency, long amount, boolean refundOwner) {
        public Liquidation {
            java.util.Objects.requireNonNull(currency);
            if (amount < 0) throw new IllegalArgumentException("Negative liquidation");
        }
    }
    /** Checks outstanding postings and the recipient's capacity before committing deletion. */
    CompletableFuture<Liquidation> liquidation(Island island);
    /** Called under the lifecycle lock with the persisted terms. Completion requires a durable zero balance. */
    CompletableFuture<Void> liquidate(Island island, Liquidation terms);
    /** Drains pending account and allowance writes without blocking the caller. */
    CompletableFuture<Void> flushAsync();
    /** Applies an already debited visitor fee without charging the visitor again. */
    CompletableFuture<TransferResult> creditPrepaid(Island island, VisitorFee fee);

    /** A debited fee and its exact tax split for a single arrival. */
    record VisitorFee(UUID tx, UUID visitor, CurrencyId coin, long gross, long net) {
        public VisitorFee {
            if (net <= 0 || net > gross) throw new IllegalArgumentException("Invalid visitor fee");
        }

        public static VisitorFee of(UUID tx, UUID visitor, CurrencyId coin, long amount, int taxPpm) {
            if (taxPpm < 0 || taxPpm >= 1_000_000) throw new IllegalArgumentException("Invalid visitor tax");
            long tax = MoneyMath128.multiplyPpm(amount, taxPpm, MoneyMath128.Rounding.FLOOR);
            return new VisitorFee(tx, visitor, coin, amount, amount - tax);
        }

        public LedgerTransfer payout(List<LedgerTransfer.Leg> recipients) {
            var legs = new ArrayList<LedgerTransfer.Leg>(recipients.size() + 2);
            legs.add(new LedgerTransfer.Leg(AccountId.SYSTEM_SINK, coin, -gross, false, Long.MAX_VALUE));
            if (net < gross) legs.add(new LedgerTransfer.Leg(AccountId.SYSTEM_TAX, coin, gross - net, false, Long.MAX_VALUE));
            long remaining = net;
            for (var leg : recipients) {
                if (leg.account().isSystem() || !leg.currency().equals(coin) || leg.deltaMinor() <= 0 || leg.deltaMinor() > remaining) {
                    throw new IllegalArgumentException("Invalid visitor fee recipient");
                }
                remaining -= leg.deltaMinor();
                legs.add(leg);
            }
            if (remaining != 0L) throw new IllegalArgumentException("Incomplete visitor fee payout");
            return new LedgerTransfer(tx, TxChannel.ISLAND_BANK, "AetherSky-Warps", visitor, legs, "warp-payout");
        }
    }
}
