package com.aether.gameplay.economy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Sealed outcome of an atomic ledger transfer enabling exhaustive Java 25 pattern matching.
 */
public sealed interface TransferResult permits TransferResult.Committed, TransferResult.Rejected {

    UUID txId();

    default boolean isCommitted() {
        return this instanceof Committed;
    }

    /** Identifies one balance across all currencies and account types. */
    record BalanceKey(AccountId account, CurrencyId currency) {
        public BalanceKey {
            Objects.requireNonNull(account);
            Objects.requireNonNull(currency);
        }
    }

    record Committed(
            UUID txId,
            Map<BalanceKey, Long> postBalances,
            boolean idempotentReplay,
            Map<BalanceKey, Long> deltas
    ) implements TransferResult {
        public Committed {
            Objects.requireNonNull(txId, "txId");
            postBalances = Map.copyOf(Objects.requireNonNull(postBalances, "postBalances"));
            deltas = Map.copyOf(Objects.requireNonNull(deltas, "deltas"));
        }

        /** Reverses the original player and treasury debits against the expense sink. */
        public List<LedgerTransfer.Leg> refundLegs(CurrencyId currency, long maxBalance) {
            var sink = new BalanceKey(AccountId.SYSTEM_SINK, currency);
            long amount = deltas.getOrDefault(sink, 0L);
            if (amount <= 0L) throw new IllegalStateException("Not an expense " + txId);
            var legs = new ArrayList<LedgerTransfer.Leg>(deltas.size());
            long remaining = amount;
            for (var entry : deltas.entrySet()) {
                var key = entry.getKey();
                if (key.equals(sink)) continue;
                long delta = entry.getValue();
                if (key.account().isSystem() || !currency.equals(key.currency()) || delta >= 0L || delta < -remaining) {
                    throw new IllegalStateException("Unexpected expense posting " + key + " for " + txId);
                }
                remaining += delta;
                legs.add(new LedgerTransfer.Leg(key.account(), currency, -delta, true, maxBalance));
            }
            if (remaining != 0L) throw new IllegalStateException("Unbalanced expense " + txId);
            legs.add(new LedgerTransfer.Leg(sink.account(), currency, -amount, false, Long.MAX_VALUE));
            return List.copyOf(legs);
        }
    }

    record Rejected(
            UUID txId,
            EconomyError error,
            String detail
    ) implements TransferResult {
        public Rejected {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(error, "error");
            Objects.requireNonNull(detail, "detail");
        }
    }
}
