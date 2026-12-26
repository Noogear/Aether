package com.aether.sky.addon.bank;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.LedgerTransfer.Leg;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import it.unimi.dsi.fastutil.longs.LongArrayList;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

final class Treasury implements IslandBankService, LedgerRoutingPolicy {
    private final SkyService sky;
    private final EconomyLedgerService ledger;
    private final PermissionService permissions;
    private final Supplier<BankBooks.BankConfig> configSupplier;
    private final BackgroundIoExecutor io;
    private final AsyncCache<UUID, Boolean> vipCache = Caffeine.newBuilder()
            .maximumSize(4096).expireAfterWrite(Duration.ofMinutes(10)).buildAsync();
    final BankBooks books;

    Treasury(BankPlugin plugin, SkyService sky, EconomyLedgerService ledger,
             PermissionService permissions, BankBooks books, Supplier<BankBooks.BankConfig> configSupplier) {
        this.sky = sky;
        this.ledger = ledger;
        this.permissions = permissions;
        this.books = books;
        this.configSupplier = configSupplier;
        io = plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
        CurrencyId coin = sky.currency();
        if (!ledger.currencies().require(coin).rules().islandBankAllowed()) {
            throw new IllegalStateException("Island banking disabled for " + coin);
        }
    }

    private BankBooks.BankConfig cfg() { return configSupplier.get(); }

    @Override public CurrencyId currency() { return sky.currency(); }

    void refreshVip(UUID player) {
        if (cfg().vipBonus() == 0L) return;
        vipCache.synchronous().invalidate(player);
        isVipAsync(player);
    }

    CompletableFuture<Boolean> isVipAsync(UUID owner) {
        if (cfg().vipBonus() == 0L) return CompletableFuture.completedFuture(false);
        return vipCache.get(owner, (id, ignored) -> permissions.hasPermissionAsync(id, "aethersky.bank.vip")).copy();
    }

    private boolean isVip(UUID owner) {
        if (cfg().vipBonus() == 0L) return false;
        Boolean cached = vipCache.synchronous().getIfPresent(owner);
        if (cached != null) return cached;
        isVipAsync(owner);
        return false;
    }

    @Override
    public void expenseRefunded(UUID refundId, UUID island, UUID actor, long amount, LocalDate chargedDayUtc) {
        books.get(island, actor).refund(refundId, amount, chargedDayUtc.toEpochDay());
    }

    @Override public CompletableFuture<Integer> flushContributions() { return books.flush(); }
    @Override public long balance(UUID island) { return ledger.balanceMinor(AccountId.island(island), sky.currency()); }
    long wallet(UUID actor) { return ledger.balanceMinor(AccountId.player(actor), sky.currency()); }

    long capacity(Island island) {
        return capacity(island, isVip(island.owner()));
    }

    long capacity(Island island, boolean vip) {
        BankBooks.BankConfig c = cfg();
        long base = c.capacity();
        if (vip) base = Math.addExact(base, c.vipBonus());
        long limit = sky.modifiers().total(island.id(), "bank_capacity_minor", base);
        return Math.min(ledger.currencies().require(sky.currency()).rules().maxBalanceMinor(), limit);
    }

    private Leg leg(AccountId id, long delta) {
        long limit = id.isSystem() ? Long.MAX_VALUE : ledger.currencies().require(sky.currency()).rules().maxBalanceMinor();
        return new Leg(id, sky.currency(), delta, !id.isSystem(), limit);
    }

    private void credit(List<Leg> legs, Island island, long amount) {
        long cap = capacity(island);
        long deposit = Math.min(amount, Math.max(0L, cap - balance(island.id())));
        if (deposit > 0L) legs.add(new Leg(AccountId.island(island.id()), sky.currency(), deposit, true, cap));
        if (amount > deposit) legs.add(leg(AccountId.player(island.owner()), amount - deposit));
    }

    private TransferResult.Committed execute(UUID tx, UUID actor, List<Leg> legs, String reason) {
        var result = ledger.executeAtomic(new LedgerTransfer(tx, TxChannel.ISLAND_BANK, "AetherSky-Bank", actor, legs, reason));
        if (result instanceof TransferResult.Rejected failure) throw new SkyProblem("errors.charge", failure.error());
        return (TransferResult.Committed) result;
    }

    @Override
    public CompletableFuture<TransferResult> creditPrepaid(Island island, VisitorFee fee) {
        return io.supply(() -> {
            var legs = new ArrayList<Leg>(2);
            credit(legs, island, fee.net());
            return fee.payout(legs);
        }).thenCompose(ledger::submit);
    }

    CompletableFuture<Integer> flushSettlement() { return ledger.flush(); }

    CompletableFuture<Integer> confirm(TransferResult.Committed receipt) {
        return ledger.confirm(receipt).thenCompose(ignored -> books.flush());
    }

    TransferResult.Committed transfer(Island island, UUID actor, long amount, boolean deposit) {
        if (amount <= 0L) throw new IllegalArgumentException("Transfer amount must be positive: " + amount);
        BankBooks.Member member = books.get(island.id(), actor);
        if (deposit) {
            var receipt = execute(UUID.randomUUID(), actor, transferLegs(island, actor, amount, true), "deposit");
            member.recordDeposit(amount);
            return receipt;
        }
        BankBooks.Reservation res = member.reserve(amount);
        if (res == null) throw new SkyProblem("addons.budget");
        TransferResult.Committed receipt;
        try {
            receipt = execute(UUID.randomUUID(), actor, transferLegs(island, actor, amount, false), "withdraw");
        } catch (RuntimeException ex) {
            member.release(res);
            throw ex;
        }
        member.commitWithdrawal(res, amount, -amount);
        return receipt;
    }

    private List<Leg> transferLegs(Island island, UUID actor, long amount, boolean deposit) {
        long delta = deposit ? amount : -amount;
        Leg islandLeg = deposit
                ? new Leg(AccountId.island(island.id()), sky.currency(), delta, true, capacity(island))
                : leg(AccountId.island(island.id()), delta);
        return List.of(leg(AccountId.player(actor), -delta), islandLeg);
    }

    TransferResult.Committed dividends(Island island, UUID actor, long amount, boolean weighted) {
        if (!island.owner().equals(actor)) throw new SkyProblem("errors.owner");
        List<UUID> eligible = new ArrayList<>();
        LongArrayList rawWeights = new LongArrayList();
        for (UUID member : sky.members(island.id()).stream().sorted().toList()) {
            long w = weighted ? books.get(island.id(), member).contribution() : 1L;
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
        var receipt = execute(UUID.randomUUID(), actor, legs, weighted ? "weighted" : "divide");
        if (weighted) deductDistributed(island.id(), eligible, shares);
        return receipt;
    }

    private void deductDistributed(UUID islandId, List<UUID> eligible, long[] shares) {
        for (int i = 0; i < eligible.size(); i++) {
            if (shares[i] > 0L) books.get(islandId, eligible.get(i)).deductContribution(shares[i]);
        }
    }

    @Override
    public Decision planExpense(RoutingRequest request, EconomyLedgerService service) {
        UUID actor = request.actorId();
        UUID id = request.islandId();
        if (actor != null && id != null && sky.currency().equals(request.currency())) {
            var member = sky.member(actor);
            if (member != null && member.id().equals(id) && sky.allowed(id, actor, "sky_bank:spend")) {
                long amount = request.amountMinor();
                if (balance(id) >= amount) {
                    var budget = books.get(id, actor);
                    var res = budget.reserve(amount);
                    if (res != null) {
                        return new Decision.Allow(List.of(leg(AccountId.island(id), -amount), leg(AccountId.SYSTEM_SINK, amount)),
                                () -> budget.commitWithdrawal(res, amount, 0L), () -> budget.release(res));
                    }
                }
            }
        }
        return Decision.Direct.INSTANCE;
    }

    @Override
    public Decision planIncome(RoutingRequest request, EconomyLedgerService service) {
        var ctx = request.context();
        Island island = request.islandId() == null ? null : sky.island(request.islandId());
        if (island != null && sky.currency().equals(request.currency())) {
            int rate = switch (ctx.channel()) {
                case MINION, CHEST_SELL -> cfg().machineTaxPpm();
                case SHOP -> island.sameIsland(sky.member(request.ownerId())) ? 0 : cfg().tenantRentPpm();
                default -> 0;
            };
            long share = MoneyMath128.multiplyPpm(request.amountMinor(), rate, MoneyMath128.Rounding.FLOOR);
            if (share > 0L) {
                var legs = new ArrayList<Leg>();
                legs.add(leg(AccountId.SYSTEM_FAUCET, -request.amountMinor()));
                if (share < request.amountMinor()) legs.add(leg(AccountId.player(request.ownerId()), request.amountMinor() - share));
                credit(legs, island, share);
                return new Decision.Allow(legs, null);
            }
        }
        return Decision.Direct.INSTANCE;
    }

    boolean needsVipForSettle(Island island, long amount) {
        BankBooks.BankConfig c = cfg();
        if (c.vipBonus() <= 0L) return false;
        long interest = computeInterest(amount, c);
        long baseCap = capacity(island, false);
        return interest > 0L && amount > baseCap - interest;
    }

    private static long computeInterest(long amount, BankBooks.BankConfig c) {
        long first = Math.min(amount, c.interest().threshold());
        return MoneyMath128.multiplyPpm(first, c.interest().basePpm(), MoneyMath128.Rounding.FLOOR)
                + MoneyMath128.multiplyPpm(amount - first, c.interest().excessPpm(), MoneyMath128.Rounding.FLOOR);
    }

    void settle(Island island, long day, long amount, boolean vip) {
        BankBooks.BankConfig c = cfg();
        long interest = computeInterest(amount, c);
        long delta = Math.min(Math.max(0L, capacity(island, vip) - amount), interest)
                - Math.min(amount, c.maintenance());
        if (delta == 0L) return;
        var tx = UUID.nameUUIDFromBytes(("daily/" + day + "/" + island.id()).getBytes(StandardCharsets.UTF_8));
        var clearing = delta > 0L ? AccountId.SYSTEM_FAUCET : AccountId.SYSTEM_SINK;
        execute(tx, island.owner(), List.of(leg(clearing, -delta), leg(AccountId.island(island.id()), delta)), "daily");
    }
}
