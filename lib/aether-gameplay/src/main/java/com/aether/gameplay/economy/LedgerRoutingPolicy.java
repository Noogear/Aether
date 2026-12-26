package com.aether.gameplay.economy;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Optional routing policy hook (e.g., implemented by {@code AetherSky} island treasuries)
 * allowing income and expenses to be split across player wallets and shared treasuries atomically.
 */
public interface LedgerRoutingPolicy {

    record Context(UUID txId, TxChannel channel, String sourcePlugin, String note) {
        public Context {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(channel, "channel");
            Objects.requireNonNull(sourcePlugin, "sourcePlugin");
            Objects.requireNonNull(note, "note");
        }
    }

    record RoutingRequest(
            Context context,
            UUID ownerId,
            @Nullable UUID actorId,
            @Nullable UUID islandId,
            CurrencyId currency,
            long amountMinor
    ) {
        public RoutingRequest {
            Objects.requireNonNull(context, "context");
            Objects.requireNonNull(ownerId, "ownerId");
            Objects.requireNonNull(currency, "currency");
            if (amountMinor <= 0L) {
                throw new IllegalArgumentException("amountMinor must be positive: " + amountMinor);
            }
        }
    }

    sealed interface Decision permits Decision.Allow, Decision.Deny, Decision.Direct {
        /** Uses the ledger's standard player transfer without a custom split. */
        enum Direct implements Decision { INSTANCE }

        /** Completion hooks must be idempotent. A failed hook can be retried independently of the debit. */
        record Allow(List<LedgerTransfer.Leg> legs, @Nullable Runnable onCommitted, @Nullable Runnable onRejected) implements Decision {
            public Allow(List<LedgerTransfer.Leg> legs, @Nullable Runnable onCommitted) {
                this(legs, onCommitted, null);
            }
            public Allow {
                legs = List.copyOf(Objects.requireNonNull(legs, "legs"));
            }
        }

        record Deny(EconomyError error, String detail) implements Decision {
            public Deny {
                Objects.requireNonNull(error, "error");
                Objects.requireNonNull(detail, "detail");
            }
        }
    }

    Decision planIncome(RoutingRequest request, EconomyLedgerService ledger);

    Decision planExpense(RoutingRequest request, EconomyLedgerService ledger);
}
