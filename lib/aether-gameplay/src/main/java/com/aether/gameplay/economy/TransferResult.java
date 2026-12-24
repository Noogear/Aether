package com.aether.gameplay.economy;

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

    record Committed(
            UUID txId,
            Map<AccountId, Long> postBalances,
            boolean idempotentReplay,
            Map<AccountId, Long> deltas
    ) implements TransferResult {
        public Committed {
            Objects.requireNonNull(txId, "txId");
            postBalances = Map.copyOf(Objects.requireNonNull(postBalances, "postBalances"));
            deltas = Map.copyOf(Objects.requireNonNull(deltas, "deltas"));
        }

        public Committed(UUID txId, Map<AccountId, Long> postBalances, boolean idempotentReplay) {
            this(txId, postBalances, idempotentReplay, Map.of());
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
