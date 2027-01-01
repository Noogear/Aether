package com.aether.gameplay.economy;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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

    /** 共用操作号和交易主体，每个币种只能出现一次。 */
    record CompositeRoutingRequest(Context context, UUID ownerId, @Nullable UUID actorId,
                                   @Nullable UUID islandId, Map<CurrencyId, Long> amounts) {
        public CompositeRoutingRequest {
            Objects.requireNonNull(context);
            Objects.requireNonNull(ownerId);
            amounts = Map.copyOf(amounts);
            if (amounts.isEmpty()) throw new IllegalArgumentException("Missing currencies");
            for (long value : amounts.values()) {
                if (value <= 0) throw new IllegalArgumentException("Non-positive amount");
            }
        }
    }

    /** 消费原始持久回执的额度服务。回调可在重启后按原扣款号重试。 */
    interface ExpenseSettlement {
        /** 一个扣款号对应一个岛屿和一种额度币种，其余币种只能从个人账户扣除。 */
        CurrencyId currency();
        CompletableFuture<Void> recovered();

        /** 入账前与岛屿清算互斥，拒绝时不得写账，句柄在持久化与额度确认后释放。 */
        com.aether.core.kernel.ResourceScope.@Nullable Registration reserveCredit(UUID transactionId, UUID island, CurrencyId currency);
        CompletableFuture<Integer> confirmExpense(TransferResult.Committed paid);
        CompletableFuture<Integer> expenseRefunded(UUID chargeId, UUID island, UUID actor, long amount);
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

    /** 无预留的个人净入账试算。提供分账的策略须与实际入账复用分摊公式。 */
    default long personalIncome(RoutingRequest request) { return request.amountMinor(); }

    Decision planIncome(RoutingRequest request, EconomyLedgerService ledger);

    Decision planExpense(RoutingRequest request, EconomyLedgerService ledger);
}
