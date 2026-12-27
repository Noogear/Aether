package com.aether.sky.addon.bank;

import org.jspecify.annotations.Nullable;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer.Leg;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.addon.bank.BankPostings.Kind;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

final class Treasury implements IslandBankService, LedgerRoutingPolicy {
    private final SkyService sky;
    private final EconomyLedgerService ledger;
    private final Function<UUID, CompletableFuture<Boolean>> vipLookup;
    private final Supplier<BankConfig> configSupplier;
    private final BackgroundIoExecutor io;
    final BankBooks books;
    volatile boolean ready;

    Treasury(BackgroundIoExecutor io, SkyService sky, EconomyLedgerService ledger,
             Function<UUID, CompletableFuture<Boolean>> vipLookup, BankBooks books,
             Supplier<BankConfig> configSupplier) {
        this.sky = sky;
        this.ledger = ledger;
        this.vipLookup = vipLookup;
        this.books = books;
        this.configSupplier = configSupplier;
        this.io = io;
        CurrencyId coin = sky.currency();
        if (!ledger.currencies().require(coin).rules().islandBankAllowed()) {
            throw new IllegalStateException("Island banking disabled for " + coin);
        }
    }

    private BankConfig cfg() { return configSupplier.get(); }

    @Override public CurrencyId currency() { return sky.currency(); }

    CompletableFuture<Boolean> isVipAsync(UUID owner) {
        return cfg().vipBonus() == 0L ? CompletableFuture.completedFuture(false) : vipLookup.apply(owner);
    }

    @Override
    public CompletableFuture<Integer> expenseRefunded(UUID chargeId, UUID island, UUID actor, long amount) {
        if (!ready) throw new SkyProblem("errors.economy");
        return books.refundAndFlush(chargeId, island, actor, amount);
    }

    @Override
    public CompletableFuture<Integer> confirmExpense(TransferResult.Committed paid) {
        if (!ready) throw new SkyProblem("errors.economy");
        return books.completeAndFlush(paid.txId(), paid);
    }

    @Override public CompletableFuture<Long> balanceAsync(UUID island) {
        return ledger.balanceAsync(AccountId.island(island), sky.currency());
    }

    @Override
    public CompletableFuture<Long> spendableAsync(UUID island, UUID actor) {
        if (!ready) return CompletableFuture.completedFuture(0L);
        var rank = sky.authorizedMemberRank(island, actor, "sky_bank:spend");
        if (rank == null) return CompletableFuture.completedFuture(0L);
        return books.remainingDailyAsync(island, actor, rank).thenCompose(remaining -> {
            if (remaining <= 0L) return CompletableFuture.completedFuture(0L);
            return balanceAsync(island).thenApply(balance -> Math.min(balance, remaining));
        });
    }

    long balance(UUID island) { return ledger.balanceMinor(AccountId.island(island), sky.currency()); }
    CompletableFuture<Long> wallet(UUID actor) { return ledger.balanceAsync(AccountId.player(actor), sky.currency()); }

    long capacity(Island island, boolean vip) {
        BankConfig c = cfg();
        long base = c.capacity();
        if (vip) base = Math.addExact(base, c.vipBonus());
        long limit = sky.modifiers().total(island.id(), "bank_capacity_minor", base);
        return Math.min(ledger.currencies().require(sky.currency()).rules().maxBalanceMinor(), limit);
    }

    private Leg leg(AccountId id, long delta) {
        long limit = id.isSystem() ? Long.MAX_VALUE : ledger.currencies().require(sky.currency()).rules().maxBalanceMinor();
        return new Leg(id, sky.currency(), delta, !id.isSystem(), limit);
    }

    private void credit(List<Leg> legs, Island island, long amount, long cap, long funds) {
        long deposit = Math.min(amount, Math.max(0L, cap - funds));
        if (deposit > 0L) legs.add(new Leg(AccountId.island(island.id()), sky.currency(), deposit, true, cap));
        if (amount > deposit) legs.add(leg(AccountId.player(island.owner()), amount - deposit));
    }

    private TransferResult.Committed execute(UUID tx, UUID actor, List<Leg> legs, String reason) {
        var result = ledger.executeAtomic(new LedgerTransfer(tx, TxChannel.ISLAND_BANK, "AetherSky-Bank", actor, legs, reason));
        if (result instanceof TransferResult.Rejected failure) throw new SkyProblem("errors.charge", failure.error().message());
        return (TransferResult.Committed) result;
    }

    @Override
    public CompletableFuture<TransferResult> creditPrepaid(Island island, VisitorFee fee) {
        return isVipAsync(island.owner()).thenApplyAsync(vip -> {
            var legs = new ArrayList<Leg>(2);
            credit(legs, island, fee.net(), capacity(island, vip), balance(island.id()));
            return fee.payout(legs);
        }, io).thenCompose(ledger::submit);
    }

    CompletableFuture<Integer> flushSettlement() { return ledger.flush(); }

    CompletableFuture<Integer> confirm(TransferResult.Committed receipt) {
        return ledger.confirm(receipt).thenCompose(ignored -> confirmExpense(receipt)).whenComplete((count, error) -> {
            if (error != null) retryPosting(receipt.txId());
        });
    }

    private void retryPosting(UUID tx) {
        if (!ready) return;
        ledger.retryNotification(tx, () -> {
            if (!ready) return;
            books.postings.recover(books, ledger, tx).whenComplete((v, error) -> {
                if (error != null) retryPosting(tx);
            });
        });
    }

    CompletableFuture<TransferResult.Committed> transfer(Island island, UUID actor, long amount, boolean deposit) {
        if (amount <= 0L) throw new IllegalArgumentException("Transfer amount must be positive: " + amount);
        var bonus = deposit ? isVipAsync(island.owner()) : CompletableFuture.completedFuture(false);
        return bonus.thenApplyAsync(vip -> post(island, actor, amount, deposit ? Kind.DEPOSIT : Kind.WITHDRAW,
                transferLegs(island, actor, amount, deposit, vip)), io);
    }

    private BankMember.@Nullable Reservation reserveWithdrawal(UUID id, UUID actor, long amount) {
        var rank = sky.authorizedMemberRank(id, actor, "sky_bank:withdraw");
        if (rank == null) throw new SkyProblem("errors.access");
        return books.reserve(id, actor, rank, amount);
    }

    private TransferResult.Committed post(Island island, UUID actor, long amount, Kind kind, List<Leg> legs) {
        UUID tx = UUID.randomUUID();
        var reservation = kind == Kind.WITHDRAW ? reserveWithdrawal(island.id(), actor, amount) : null;
        if (kind == Kind.DEPOSIT && sky.authorizedMemberRank(island.id(), actor, "sky_bank:deposit") == null) {
            throw new SkyProblem("errors.access");
        }
        if (kind == Kind.WITHDRAW && reservation == null) throw new SkyProblem("addons.budget");
        try {
            if (!books.prepareIntent(tx, island.id(), actor, sky.currency(), kind, amount, reservation)) {
                throw new SkyProblem("errors.charge", EconomyError.IDEMPOTENCY_CONFLICT.message());
            }
        } catch (RuntimeException ex) {
            if (reservation != null) books.release(island.id(), actor, reservation);
            throw ex;
        }
        try {
            return execute(tx, actor, legs, kind.name().toLowerCase(java.util.Locale.ROOT));
        } catch (SkyProblem denied) {
            reject(tx);
            throw denied;
        } catch (RuntimeException unknown) {
            retryPosting(tx);
            throw unknown;
        }
    }

    private void reject(UUID tx) {
        books.complete(tx, null);
        books.flush().exceptionally(failure -> {
            org.slf4j.LoggerFactory.getLogger(Treasury.class).error("Failed to clear rejected bank posting {}", tx, failure);
            return 0;
        });
    }

    private List<Leg> transferLegs(Island island, UUID actor, long amount, boolean deposit, boolean vip) {
        long delta = deposit ? amount : -amount;
        Leg islandLeg = deposit
                ? new Leg(AccountId.island(island.id()), sky.currency(), delta, true, capacity(island, vip))
                : leg(AccountId.island(island.id()), delta);
        return List.of(leg(AccountId.player(actor), -delta), islandLeg);
    }

    TransferResult.Committed dividends(Island island, UUID actor, Set<UUID> members, long amount, boolean weighted) {
        if (!island.owner().equals(actor)) throw new SkyProblem("errors.owner");
        if (weighted && books.postings.unsettled(island.id())) throw new SkyProblem("errors.charge", EconomyError.STORAGE_BUSY.message());
        Object2LongMap<UUID> contributions = weighted ? books.loadContributions(island.id(), members) : Object2LongMaps.emptyMap();
        List<UUID> sortedMembers = new ArrayList<>(members);
        sortedMembers.sort(null);
        List<UUID> eligible = new ArrayList<>();
        LongArrayList rawWeights = new LongArrayList();
        for (UUID member : sortedMembers) {
            long w = weighted ? contributions.getLong(member) : 1L;
            if (w > 0L) {
                eligible.add(member);
                rawWeights.add(w);
            }
        }
        if (eligible.isEmpty()) throw new SkyProblem("addons.no-weight");
        long[] shares = MoneyMath128.splitProportional(amount, rawWeights.toLongArray());
        var legs = new ArrayList<Leg>();
        legs.add(leg(AccountId.island(island.id()), -amount));
        for (int i = 0; i < eligible.size(); i++) {
            if (shares[i] > 0L) legs.add(leg(AccountId.player(eligible.get(i)), shares[i]));
        }
        return weighted ? post(island, actor, amount, Kind.WEIGHTED, legs)
                : execute(UUID.randomUUID(), actor, legs, "divide");
    }

    @Override
    public Decision planExpense(RoutingRequest request, EconomyLedgerService service) {
        UUID actor = request.actorId();
        UUID id = request.islandId();
        var coin = request.currency();
        if (actor == null || id == null || !sky.currency().equals(coin)) return Decision.Direct.INSTANCE;
        if (!ready) return new Decision.Deny(EconomyError.STORAGE_BUSY, "Bank recovery in progress");
        UUID tx = request.context().txId();
        long amount = request.amountMinor();
        if (books.postings.pendingExpense(tx, id, actor, coin, amount)) return PENDING;
        var rank = sky.authorizedMemberRank(id, actor, "sky_bank:spend");
        if (rank == null || balance(id) < amount) return Decision.Direct.INSTANCE;
        return reserveExpense(tx, id, actor, rank, coin, amount);
    }

    private static final Decision.Deny PENDING = new Decision.Deny(EconomyError.STORAGE_BUSY, "Expense already pending");

    private Decision reserveExpense(UUID tx, UUID id, UUID actor, SkyService.TemplateRank rank, CurrencyId coin, long amount) {
        var reservation = books.reserve(id, actor, rank, amount);
        if (reservation == null) return Decision.Direct.INSTANCE;
        try {
            if (books.prepareIntent(tx, id, actor, coin, Kind.EXPENSE, amount, reservation)) {
                return new Decision.Allow(List.of(leg(AccountId.island(id), -amount), leg(AccountId.SYSTEM_SINK, amount)),
                        null, () -> reject(tx));
            }
        } catch (RuntimeException ex) {
            books.release(id, actor, reservation);
            throw ex;
        }
        books.release(id, actor, reservation);
        return PENDING;
    }

    @Override
    public Decision planIncome(RoutingRequest request, EconomyLedgerService service) {
        Island island = request.islandId() == null ? null : sky.island(request.islandId());
        if (island == null || !sky.currency().equals(request.currency())) return Decision.Direct.INSTANCE;
        int rate = switch (request.context().channel()) {
            case MINION, CHEST_SELL -> cfg().machineTaxPpm();
            case SHOP -> island.sameIsland(sky.member(request.ownerId())) ? 0 : cfg().tenantRentPpm();
            default -> 0;
        };
        long share = MoneyMath128.multiplyPpm(request.amountMinor(), rate, MoneyMath128.Rounding.FLOOR);
        if (share == 0L) return Decision.Direct.INSTANCE;
        long funds = balance(island.id());
        long cap = capacity(island, false);
        if (share > cap - funds) {
            // A pending entitlement must never send the island's share to the owner's wallet.
            var vip = isVipAsync(island.owner());
            if (vip.state() != java.util.concurrent.Future.State.SUCCESS) {
                return new Decision.Deny(EconomyError.STORAGE_BUSY, "Island bank capacity unavailable");
            }
            if (vip.resultNow()) cap = capacity(island, true);
        }
        var legs = new ArrayList<Leg>();
        legs.add(leg(AccountId.SYSTEM_FAUCET, -request.amountMinor()));
        if (share < request.amountMinor()) legs.add(leg(AccountId.player(request.ownerId()), request.amountMinor() - share));
        credit(legs, island, share, cap, funds);
        return new Decision.Allow(legs, null);
    }

    boolean needsVipForSettle(Island island, long amount) {
        BankConfig c = cfg();
        if (c.vipBonus() <= 0L) return false;
        long interest = computeInterest(amount, c);
        long baseCap = capacity(island, false);
        return interest > 0L && amount > baseCap - interest;
    }

    private static long computeInterest(long amount, BankConfig c) {
        long first = Math.min(amount, c.interest().threshold());
        return MoneyMath128.multiplyPpm(first, c.interest().basePpm(), MoneyMath128.Rounding.FLOOR)
                + MoneyMath128.multiplyPpm(amount - first, c.interest().excessPpm(), MoneyMath128.Rounding.FLOOR);
    }

    void settle(Island island, long day, long amount, boolean vip) {
        BankConfig c = cfg();
        long interest = computeInterest(amount, c);
        long delta = Math.min(Math.max(0L, capacity(island, vip) - amount), interest)
                - Math.min(amount, c.maintenance());
        if (delta == 0L) return;
        var tx = UUID.nameUUIDFromBytes(("daily/" + day + "/" + island.id()).getBytes(StandardCharsets.UTF_8));
        var clearing = delta > 0L ? AccountId.SYSTEM_FAUCET : AccountId.SYSTEM_SINK;
        execute(tx, island.owner(), List.of(leg(clearing, -delta), leg(AccountId.island(island.id()), delta)), "daily");
    }
}
