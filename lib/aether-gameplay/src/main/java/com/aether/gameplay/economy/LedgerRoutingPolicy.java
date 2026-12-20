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

    record RoutingRequest(
            UUID txId,
            TxChannel channel,
            String sourcePlugin,
            UUID ownerId,
            @Nullable UUID actorId,
            @Nullable UUID islandId,
            CurrencyId currency,
            long amountMinor,
            String note
    ) {
        public RoutingRequest {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(channel, "channel");
            Objects.requireNonNull(sourcePlugin, "sourcePlugin");
            Objects.requireNonNull(ownerId, "ownerId");
            Objects.requireNonNull(currency, "currency");
            Objects.requireNonNull(note, "note");
            if (amountMinor <= 0L) {
                throw new IllegalArgumentException("amountMinor must be positive: " + amountMinor);
            }
        }
    }

    sealed interface Decision permits Decision.Allow, Decision.Deny {
        record Allow(List<LedgerTransfer.Leg> legs, @Nullable Runnable onCommitted) implements Decision {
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
