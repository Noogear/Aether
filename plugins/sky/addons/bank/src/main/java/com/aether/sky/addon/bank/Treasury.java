package com.aether.sky.addon.bank;

import com.aether.core.config.YamlSection;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.LedgerTransfer.Leg;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class Treasury implements IslandBankService, LedgerRoutingPolicy {
    private static final CurrencyId COIN = CurrencyId.COINS;
    private final SkyService sky;
    private final EconomyLedgerService ledger;
    private final YamlSection config;
    private final BackgroundIoExecutor io;
    final BankBooks books;
    final Set<UUID> patrons = ConcurrentHashMap.newKeySet();

    Treasury(BankPlugin plugin, SkyService sky, EconomyLedgerService ledger, BankBooks books, YamlSection config) {
        this.sky = sky;
        this.ledger = ledger;
        this.books = books;
        this.config = config;
        io = plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
        if (!ledger.currencies().require(COIN).rules().islandBankAllowed()) throw new IllegalStateException("Island banking disabled");
        for (String key : List.of("machine-tax-ppm", "tenant-rent-ppm", "interest.base-ppm", "interest.excess-ppm")) {
            BankMath.portion(100, config.intValue(key, 0));
        }
        if (config.longValue("maintenance", 0) < 0 || config.longValue("interest.threshold", 0) < 0) {
            throw new IllegalArgumentException("Invalid maintenance configuration");
        }
    }

    @Override
    public void expenseRefunded(UUID island, UUID actor, long amount, long chargedDayUtc) {
        books.get(island, actor).refund(amount, chargedDayUtc);
    }

    @Override public CompletableFuture<Integer> flushContributions() { return books.flush(); }
    @Override public CompletableFuture<Long> balance(UUID island) { return io.supply(() -> funds(island)); }
    long wallet(UUID actor) { return ledger.balanceMinor(AccountId.player(actor), COIN); }
    long funds(UUID island) { return ledger.balanceMinor(AccountId.island(island), COIN); }

    long capacity(Island island) {
        long base = config.longValue("capacity", 10000000);
        if (patrons.contains(island.owner())) base = Math.addExact(base, config.longValue("vip-bonus", 0));
        long limit = sky.modifiers().total(island.id(), "bank_capacity_minor", base);
        return Math.min(ledger.currencies().require(COIN).rules().maxBalanceMinor(), limit);
    }

    private Leg leg(AccountId id, long delta) {
        long limit = id.isSystem() ? Long.MAX_VALUE : ledger.currencies().require(COIN).rules().maxBalanceMinor();
        return new Leg(id, COIN, delta, !id.isSystem(), limit);
    }

    private void credit(List<Leg> legs, Island island, long amount) {
        long cap = capacity(island);
        long deposit = Math.min(amount, Math.max(0, cap - funds(island.id())));
        if (deposit > 0) legs.add(new Leg(AccountId.island(island.id()), COIN, deposit, true, cap));
        if (amount > deposit) legs.add(leg(AccountId.player(island.owner()), amount - deposit));
    }

    private TransferResult execute(UUID tx, UUID actor, List<Leg> legs, String reason) {
        var result = ledger.executeAtomic(new LedgerTransfer(tx, TxChannel.ISLAND_BANK, "AetherSky-Bank", actor, legs, reason));
        if (result instanceof TransferResult.Rejected failure) throw new SkyProblem("errors.charge", failure.error());
        return result;
    }

    @Override
    public CompletableFuture<TransferResult> collect(UUID tx, Island island, UUID visitor, long amount, int taxPpm) {
        return settleVisit(tx, island, visitor, amount, taxPpm, AccountId.player(visitor));
    }

    @Override
    public CompletableFuture<TransferResult> creditPrepaid(UUID tx, Island island, UUID visitor, long amount, int taxPpm) {
        return settleVisit(tx, island, visitor, amount, taxPpm, AccountId.SYSTEM_SINK);
    }

    private CompletableFuture<TransferResult> settleVisit(UUID tx, Island island, UUID visitor, long amount, int taxPpm, AccountId payer) {
        if (amount <= 0 || taxPpm < 0 || taxPpm >= 1000000) throw new SkyProblem("addons.amount");
        return io.supply(() -> {
            if (!payer.isSystem() && !island.equals(sky.island(island.id()))) throw new SkyProblem("errors.stale");
            var legs = new ArrayList<Leg>();
            long tax = BankMath.portion(amount, taxPpm);
            legs.add(leg(payer, -amount));
            if (tax > 0) legs.add(leg(AccountId.SYSTEM_TAX, tax));
            credit(legs, island, amount - tax);
            var result = execute(tx, visitor, legs, "warp");
            if (result instanceof TransferResult.Committed c && !c.idempotentReplay()) {
                notifyIncome(island, amount - tax);
            }
            return result;
        });
    }

    private void notifyIncome(Island island, long amount) {
        try {
            sky.notifyPlayer(island.owner(), "addons.warped", amount);
        } catch (RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(Treasury.class).warn("Failed to queue warp receipt", ex);
        }
    }

    private void ensureMember(Island island, UUID actor, long amount, String permission) {
        if (amount <= 0 || !island.equals(sky.member(actor)) || !sky.allowed(island.id(), actor, permission)) {
            throw new SkyProblem("errors.stale");
        }
    }

    void transfer(Island island, UUID actor, long amount, boolean deposit) {
        String key = deposit ? "sky_bank:deposit" : "sky_bank:withdraw";
        UUID id = island.id();
        ensureMember(island, actor, amount, key);
        var member = books.get(id, actor);
        long delta = deposit ? amount : -amount;
        var legs = List.of(leg(AccountId.player(actor), -delta),
                deposit ? new Leg(AccountId.island(id), COIN, delta, true, capacity(island)) : leg(AccountId.island(id), delta));
        if (!deposit && !member.reserve(amount)) throw new SkyProblem("addons.budget");
        try {
            execute(UUID.randomUUID(), actor, legs, deposit ? "deposit" : "withdraw");
        } catch (RuntimeException ex) {
            if (!deposit) member.release(amount);
            throw ex;
        }
        member.commit(deposit ? 0 : amount, delta);
        if (deposit && amount >= config.longValue("notify-above", 100000)) sky.notifyPlayer(island.owner(), "addons.deposit-alert", amount);
    }

    void dividends(Island island, UUID actor, long amount, boolean weighted) {
        if (!island.equals(sky.member(actor)) || !island.owner().equals(actor)) throw new SkyProblem("errors.owner");
        var weights = sky.members(island.id()).stream().sorted().map(member ->
                new BankMath.Share(member, weighted ? books.get(island.id(), member).contribution() : 1)).toList();
        var legs = new ArrayList<Leg>();
        legs.add(leg(AccountId.island(island.id()), -amount));
        for (var share : BankMath.split(amount, weights)) legs.add(leg(AccountId.player(share.member()), share.amount()));
        execute(UUID.randomUUID(), actor, legs, weighted ? "weighted" : "divide");
    }

    @Override
    public Decision planExpense(RoutingRequest request, EconomyLedgerService service) {
        var ctx = request.context();
        var currency = service.currencies().require(request.currency());
        var direct = LedgerTransfer.burn(ctx.txId(), ctx.channel(), ctx.sourcePlugin(), request.actorId(),
                AccountId.player(request.ownerId()), currency, request.amountMinor(), ctx.note());
        var wallet = new Decision.Allow(direct.legs(), null);
        UUID actor = request.actorId();
        UUID id = request.islandId();
        if (actor == null || id == null || !COIN.equals(request.currency())) return wallet;
        var member = sky.member(actor);
        if (member == null || !member.id().equals(id) || !sky.allowed(id, actor, "sky_bank:spend")) return wallet;
        long amount = request.amountMinor();
        var budget = books.get(id, actor);
        if (funds(id) < amount || !budget.reserve(amount)) return wallet;
        return new Decision.Allow(List.of(leg(AccountId.island(id), -amount), leg(AccountId.SYSTEM_SINK, amount)),
                () -> budget.commit(amount, 0), () -> budget.release(amount));
    }

    @Override
    public Decision planIncome(RoutingRequest request, EconomyLedgerService service) {
        var ctx = request.context();
        var currency = service.currencies().require(request.currency());
        var direct = LedgerTransfer.mint(ctx.txId(), ctx.channel(), ctx.sourcePlugin(), request.actorId(),
                AccountId.player(request.ownerId()), currency, request.amountMinor(), ctx.note());
        Island island = request.islandId() == null ? null : sky.island(request.islandId());
        if (island == null || !COIN.equals(request.currency())) return new Decision.Allow(direct.legs(), null);
        int rate = switch (ctx.channel()) {
            case MINION, CHEST_SELL -> config.intValue("machine-tax-ppm", 0);
            case SHOP -> island.equals(sky.member(request.ownerId())) ? 0 : config.intValue("tenant-rent-ppm", 0);
            default -> 0;
        };
        long share = BankMath.portion(request.amountMinor(), rate);
        if (share == 0) return new Decision.Allow(direct.legs(), null);
        var legs = new ArrayList<Leg>();
        legs.add(leg(AccountId.SYSTEM_FAUCET, -request.amountMinor()));
        if (share < request.amountMinor()) legs.add(leg(AccountId.player(request.ownerId()), request.amountMinor() - share));
        credit(legs, island, share);
        return new Decision.Allow(legs, null);
    }

    void settle(Island island, long day) {
        long amount = funds(island.id());
        if (amount <= 0) return;
        long first = Math.min(amount, config.longValue("interest.threshold", 0));
        long interest = BankMath.portion(first, config.intValue("interest.base-ppm", 0))
                + BankMath.portion(amount - first, config.intValue("interest.excess-ppm", 0));
        long delta = Math.min(Math.max(0, capacity(island) - amount), interest)
                - Math.min(amount, config.longValue("maintenance", 0));
        if (delta == 0) return;
        var tx = UUID.nameUUIDFromBytes(("daily/" + day + "/" + island.id()).getBytes(StandardCharsets.UTF_8));
        var clearing = delta > 0 ? AccountId.SYSTEM_FAUCET : AccountId.SYSTEM_SINK;
        execute(tx, island.owner(), List.of(leg(clearing, -delta), leg(AccountId.island(island.id()), delta)), "daily");
    }
}
