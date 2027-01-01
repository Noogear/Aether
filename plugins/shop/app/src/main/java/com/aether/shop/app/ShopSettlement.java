package com.aether.shop.app;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy.CompositeRoutingRequest;
import com.aether.gameplay.economy.LedgerRoutingPolicy.Context;
import com.aether.gameplay.economy.LedgerRoutingPolicy.ExpenseSettlement;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.gameplay.economy.TransferResult.Committed;
import com.aether.gameplay.economy.TxChannel;
import com.aether.gameplay.player.ItemTransferLedger.State;
import com.aether.shop.api.MarketQuote.FundingMode;
import com.aether.shop.app.ShopIntent.Order;
import com.aether.shop.app.ShopIntent.Phase;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;

/** 物品与货币各有持久化边界。只有确认回执的交易才能进入本地交付事务。 */
record ShopSettlement(ShopJournal journal, EconomyLedgerService ledger, BackgroundIoExecutor io,
                      ResourceReservationManager resources) {
    private static final String SOURCE = "AetherShop";

    CompletableFuture<ShopIntent> trade(Order order, Supplier<CompletableFuture<Boolean>> admit) {
        return trade(order, null, admit);
    }

    CompletableFuture<ShopIntent> trade(Order order, @Nullable UUID ticket, Supplier<CompletableFuture<Boolean>> admit) {
        return resources.submit(order.resources().keys(), () -> io.supply(() -> journal.begin(order, ticket))
                .thenCompose(intent -> {
                    var check = completedFuture(admit).thenCompose(Supplier::get);
                    if (intent.phase() == Phase.TAKING_ITEM) {
                        return check.thenApplyAsync(removed -> journal.taken(intent, removed), io)
                                .exceptionallyCompose(error -> failAfter(error, () -> journal.freezeWithdrawal(intent)))
                                .thenCompose(held -> held.phase() == Phase.HELD ? post(order, held) : completedFuture(held));
                    }
                    return check.exceptionallyCompose(error -> failAfter(error, () -> journal.rollback(intent)))
                            .thenCompose(ok -> ok ? post(order, intent) : io.supply(() -> journal.rollback(intent)));
                }));
    }

    private CompletableFuture<ShopIntent> post(Order order, ShopIntent intent) {
        return io.supply(() -> route(order, intent)).thenCompose(result -> {
            if (result instanceof TransferResult.Rejected denied) {
                if (denied.error() == EconomyError.IDEMPOTENCY_CONFLICT) {
                    return failedFuture(new IllegalStateException("Conflicting ledger operation " + intent.op()));
                }
                return io.supply(() -> journal.rollback(journal.load(intent.op())));
            }
            var paid = (Committed) result;
            return ledger.confirm(paid).thenCompose(v -> settle(intent.op(), paid));
        }).exceptionallyCompose(error -> recordFailure(intent.op(), error));
    }

    private TransferResult route(Order order, ShopIntent intent) {
        var context = new Context(intent.ids().tx(), order.channel(), SOURCE, intent.op().toString());
        var request = new CompositeRoutingRequest(context, intent.player(), intent.player(), order.island(), order.quote().amounts());
        Consumer<LedgerTransfer> persist = transfer -> {
            if (order.quote().funding() == FundingMode.ROUTED && order.policy() != ledger.routingPolicy()) {
                throw new IllegalStateException("Routing policy changed before payment");
            }
            if (intent.buying()) {
                var debit = treasuryDebit(transfer.deltas());
                if (debit != null && (!(order.policy() instanceof ExpenseSettlement bank)
                        || !bank.currency().equals(debit.currency()))) throw new IllegalStateException("Unsettleable treasury expense");
            }
            journal.paying(intent, transfer);
        };
        if (order.quote().funding() == FundingMode.WALLET_ONLY) {
            return ledger.walletExpense(request, persist);
        }
        return intent.buying() ? ledger.routeCompositeExpense(request, persist) : ledger.routeCompositeIncome(request, persist);
    }

    private CompletableFuture<ShopIntent> recordFailure(UUID op, Throwable error) {
        return failAfter(error, () -> {
            var intent = journal.load(op);
            switch (intent.phase()) {
                case PAYING -> journal.mark(intent, Phase.PENDING_RECONCILE);
                case INIT, HELD -> journal.rollback(intent);
                default -> throw new IllegalStateException("Unexpected phase " + intent.phase());
            }
        });
    }

    private <T> CompletableFuture<T> failAfter(Throwable error, Runnable record) {
        return io.run(record).handle((v, failure) -> {
            if (failure != null) error.addSuppressed(failure);
            throw new java.util.concurrent.CompletionException(error);
        });
    }

    private CompletableFuture<ShopIntent> settle(UUID op, Committed paid) {
        return completedFuture(op).thenComposeAsync(id -> {
            var intent = journal.load(id);
            var commit = journal.verifiedSettlement(intent, paid);
            return quota(intent, paid, false).thenApplyAsync(v -> commit.get(), io);
        }, io);
    }

    private static @Nullable BalanceKey treasuryDebit(Map<BalanceKey, Long> deltas) {
        BalanceKey debit = null;
        for (var key : deltas.keySet()) {
            if (key.account().type() != AccountId.Type.ISLAND) continue;
            if (debit != null) throw new IllegalArgumentException("Only one treasury allowance per charge");
            debit = key;
        }
        return debit;
    }

    private CompletableFuture<?> quota(ShopIntent intent, Committed paid, boolean refund) {
        if (!intent.buying()) return completedFuture(null);
        var key = treasuryDebit(paid.deltas());
        if (key == null) return completedFuture(null);
        if (!(ledger.routingPolicy() instanceof ExpenseSettlement bank) || !bank.currency().equals(key.currency())) {
            return failedFuture(new IllegalStateException("Treasury unavailable for " + intent.op()));
        }
        if (!refund) return bank.recovered().thenCompose(v -> bank.confirmExpense(paid));
        var island = UUID.fromString(key.account().ownerKey());
        return bank.recovered().thenCompose(v -> bank.expenseRefunded(
                paid.txId(), island, intent.player(), Math.negateExact(paid.deltas().get(key))));
    }

    /** 领取和退款争用同一张 READY 票据。退款先撤票，重启仍沿用首次分配的反向交易号。 */
    CompletableFuture<ShopIntent> refund(UUID op, String reviewer) {
        return resources.submit(java.util.List.of("reconcile:" + op),
                () -> io.supply(() -> journal.startRefund(op, reviewer)).thenCompose(this::reverse));
    }

    private CompletableFuture<ShopIntent> reverse(ShopIntent intent) {
        return ledger.durableReceipt(intent.ids().tx()).thenComposeAsync(paid -> {
            if (paid == null) throw new IllegalStateException("Missing charge " + intent.op());
            journal.verify(intent, paid);
            return ledger.durableReceipt(intent.ids().refund()).thenCompose(previous -> {
                if (previous != null) return finishRefund(intent, paid, previous);
                var transfer = new LedgerTransfer(intent.ids().refund(), TxChannel.REFUND, SOURCE, intent.player(),
                        paid.refundAllLegs(ledger.currencies()), intent.op().toString());
                return submitRefund(intent, paid, transfer);
            });
        }, io);
    }

    private CompletableFuture<ShopIntent> submitRefund(ShopIntent intent, Committed paid, LedgerTransfer transfer) {
        var key = treasuryDebit(paid.deltas());
        if (key == null) return ledger.submit(transfer).thenCompose(result -> finishRefund(intent, paid, result));
        if (!(ledger.routingPolicy() instanceof ExpenseSettlement bank) || !bank.currency().equals(key.currency())) {
            return io.supply(() -> journal.refundOutcome(intent, false));
        }
        var island = UUID.fromString(key.account().ownerKey());
        return bank.recovered().thenCompose(v -> {
            var lease = bank.reserveCredit(transfer.txId(), island, key.currency());
            if (lease == null) return io.supply(() -> journal.refundOutcome(intent, false));
            return completedFuture(transfer).thenCompose(ledger::submit)
                    .thenCompose(result -> finishRefund(intent, paid, result))
                    .whenComplete((done, error) -> lease.close());
        });
    }

    private CompletableFuture<ShopIntent> finishRefund(ShopIntent intent, Committed paid, TransferResult result) {
        if (result instanceof TransferResult.Rejected denied && denied.error() != EconomyError.IDEMPOTENCY_CONFLICT) {
            return io.supply(() -> journal.refundOutcome(intent, false));
        }
        if (!(result instanceof Committed receipt) || !receipt.txId().equals(intent.ids().refund())
                || !receipt.deltas().keySet().equals(paid.deltas().keySet())
                || paid.deltas().entrySet().stream().anyMatch(leg ->
                        receipt.deltas().get(leg.getKey()) != Math.negateExact(leg.getValue()))) {
            return failedFuture(new IllegalStateException("Unconfirmed refund " + intent.op()));
        }
        return quota(intent, paid, true).thenApplyAsync(v -> journal.refundOutcome(intent, true), io);
    }

    CompletableFuture<Boolean> reconcile(UUID op) {
        return resources.submit(java.util.List.of("reconcile:" + op), () -> io.supply(() -> journal.awaitingReceipt(op))
                .thenCompose(intent -> {
                    if (intent == null) return completedFuture(false);
                    if (intent.buying() && ledger.routingPolicy() instanceof ExpenseSettlement bank
                            && !bank.recovered().isDone() && journal.islandCharge(op)) return completedFuture(false);
                    return ledger.durableReceipt(intent.ids().tx()).thenCompose(paid -> {
                        if (paid == null) return completedFuture(false);
                        if (intent.phase() != Phase.REFUNDING) return settle(op, paid).thenApply(v -> true);
                        return ledger.durableReceipt(intent.ids().refund()).thenComposeAsync(refund -> {
                            if (refund == null) return completedFuture(false);
                            journal.verify(intent, paid);
                            return finishRefund(intent, paid, refund).thenApply(v -> true);
                        }, io);
                    });
                }));
    }

    /** 仅在受理新交易之前执行。运行中不能用暂时查不到回执来推断付款失败。 */
    CompletableFuture<Void> recover(java.util.function.BiConsumer<UUID, Throwable> failure) {
        return ledger.flush().thenRunAsync(() -> {
            journal.items().freezeInFlightOnStartup();
            journal.items().returnHeldOnStartup();
            ShopRewards.recover(journal.pool());
        }, io).thenCompose(v -> page("", failure))
                .thenRunAsync(() -> journal.index().hydrate(journal.pool()), io);
    }

    private CompletableFuture<Void> page(String cursor, java.util.function.BiConsumer<UUID, Throwable> failure) {
        return io.supply(() -> journal.pending(cursor)).thenCompose(rows -> {
            if (rows.isEmpty()) return completedFuture(null);
            CompletableFuture<Void> chain = completedFuture(null);
            for (var row : rows) chain = chain.thenComposeAsync(v -> resume(row, failure), io);
            return chain.thenCompose(v -> page(rows.getLast().op().toString(), failure));
        });
    }

    private CompletableFuture<Void> resume(ShopIntent row, java.util.function.BiConsumer<UUID, Throwable> failure) {
        // 仅涉及岛款的单据等待银行。等待期间保留原预留和票据，普通交易可独立恢复。
        if (row.buying() && row.phase() != Phase.INIT && journal.islandCharge(row.op())
                && ledger.routingPolicy() instanceof ExpenseSettlement bank) {
            var ready = bank.recovered();
            if (!ready.isDone()) {
                ready.thenComposeAsync(v -> resources.submit(java.util.List.of("reconcile:" + row.op()),
                        () -> recover(row)), io).whenComplete((v, error) -> {
                    if (error != null) failure.accept(row.op(), error);
                });
                return completedFuture(null);
            }
        }
        return recover(row).exceptionally(error -> {
            failure.accept(row.op(), error);
            return null;
        });
    }

    private CompletableFuture<Void> recover(ShopIntent intent) {
        return switch (intent.phase()) {
            case TAKING_ITEM -> {
                journal.mark(intent, Phase.FROZEN);
                yield completedFuture(null);
            }
            case INIT, HELD -> {
                journal.rollback(intent);
                yield completedFuture(null);
            }
            case PAYING, PENDING_RECONCILE -> ledger.durableReceipt(intent.ids().tx()).thenComposeAsync(paid -> {
                if (paid != null) return settle(intent.op(), paid).thenAccept(ignored -> {});
                journal.rollback(intent);
                return completedFuture(null);
            }, io);
            case REFUNDING -> reverse(intent).thenAccept(ignored -> {});
            default -> failedFuture(new IllegalStateException("Unexpected pending operation " + intent.op()));
        };
    }

    CompletableFuture<Boolean> claim(UUID player, UUID ticket,
                                     java.util.function.Function<String, CompletableFuture<Boolean>> give) {
        var items = journal.items();
        return items.findById(ticket).thenCompose(row -> {
            if (row == null || !row.owner().equals(player) || row.state() != State.READY) return completedFuture(false);
            String actor = player.toString();
            return items.transition(ticket, State.READY, State.GIVING, actor).thenCompose(won -> {
                if (!won) return completedFuture(false);
                var work = completedFuture(row.payload()).thenCompose(give)
                        .thenApplyAsync(given -> journal.delivery(ticket, actor, given), io);
                return items.guard(ticket, work);
            });
        });
    }
}
