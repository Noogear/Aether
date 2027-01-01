package com.aether.gameplay.economy;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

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

        /** A single-currency expense must not accidentally reverse other currencies. */
        public List<LedgerTransfer.Leg> refundLegs(CurrencyId currency, long maxBalance) {
            return reverse(id -> {
                if (!currency.equals(id)) throw new IllegalStateException("Unexpected currency for " + txId);
                return maxBalance;
            });
        }

        /** 校验各币种独立守恒后逐腿冲回原付款人，不经过收入路由。 */
        public List<LedgerTransfer.Leg> refundAllLegs(CurrencyRegistry currencies) {
            return reverse(id -> currencies.require(id).rules().maxBalanceMinor());
        }

        private List<LedgerTransfer.Leg> reverse(java.util.function.ToLongFunction<CurrencyId> limits) {
            var legs = new ArrayList<LedgerTransfer.Leg>(deltas.size());
            var remaining = new Object2LongOpenHashMap<CurrencyId>();
            if (deltas.isEmpty()) throw new IllegalStateException("Empty expense " + txId);
            for (var entry : deltas.entrySet()) {
                var key = entry.getKey();
                long delta = entry.getValue();
                boolean sink = AccountId.SYSTEM_SINK.equals(key.account());
                if (sink ? delta <= 0 : key.account().isSystem() || delta >= 0) {
                    throw new IllegalStateException("Unexpected expense posting " + key + " for " + txId);
                }
                long limit = sink ? Long.MAX_VALUE : limits.applyAsLong(key.currency());
                remaining.put(key.currency(), Math.addExact(remaining.getLong(key.currency()), delta));
                legs.add(new LedgerTransfer.Leg(key.account(), key.currency(), Math.negateExact(delta), !sink, limit));
            }
            for (long sum : remaining.values()) {
                if (sum != 0) throw new IllegalStateException("Unbalanced expense " + txId);
            }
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
