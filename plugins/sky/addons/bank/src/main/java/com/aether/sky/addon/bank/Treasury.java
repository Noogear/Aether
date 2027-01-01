package com.aether.sky.addon.bank;

import com.aether.sky.api.IslandGrowthService;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer.Leg;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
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
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

final class Treasury implements IslandBankService, LedgerRoutingPolicy {
    enum Adjustment {
        GIVE, TAKE, SET;

        static Adjustment parse(String value) {
            return switch (value) {
                case "give" -> GIVE;
                case "take" -> TAKE;
                case "set" -> SET;
                default -> throw new SkyProblem("errors.invalid");
            };
        }
    }

    private final ConcurrentHashMap<UUID, UUID> incomes = new ConcurrentHashMap<>();
    private final SkyService sky;
    private final EconomyLedgerService ledger;
    private final Function<UUID, CompletableFuture<Boolean>> vipLookup;
    private final Supplier<BankConfig> configSupplier;
    private final BackgroundIoExecutor io;
    final BankBooks books;
    volatile boolean ready;
    final CompletableFuture<Void> recovery = new CompletableFuture<>();

    @Override public CompletableFuture<Void> recovered() { return recovery.copy(); }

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

    @Override
    public com.aether.core.kernel.ResourceScope.@Nullable Registration reserveCredit(UUID tx, UUID island, CurrencyId coin) {
        if (incomes.putIfAbsent(tx, island) != null) return null;
        boolean granted = false;
        try {
            Island target = sky.island(island);
            granted = ready && target != null && currency().equals(coin) && sky.trusted(island, target.owner());
            return granted ? () -> incomes.remove(tx, island) : null;
        } finally {
            if (!granted) incomes.remove(tx, island);
        }
    }

    @Override public CompletableFuture<Long> balanceAsync(UUID island) {
        return ledger.balanceAsync(AccountId.island(island), sky.currency());
    }

    @Override
    public CompletableFuture<Long> spendableAsync(UUID island, UUID actor) {
        if (!ready || books.personal(actor)) return CompletableFuture.completedFuture(0L);
        var rank = counterRank(island, actor, "sky_bank:spend");
        if (rank == null) return CompletableFuture.completedFuture(0L);
        return books.remainingDailyAsync(island, actor, rank, cfg().policy().day(System.currentTimeMillis())).thenCompose(remaining -> {
            if (remaining <= 0L) return CompletableFuture.completedFuture(0L);
            return balanceAsync(island).thenApply(balance -> Math.min(balance, remaining));
        });
    }

    CompletableFuture<Integer> setMode(UUID actor, String mode) {
        return switch (mode.toUpperCase(java.util.Locale.ROOT)) {
            case "AUTO" -> books.personal(actor, false);
            case "PERSONAL" -> books.personal(actor, true);
            default -> throw new SkyProblem("errors.invalid");
        };
    }

    @Nullable Long cachedBalance(UUID island) {
        return ledger.balanceIfReady(AccountId.island(island), sky.currency());
    }

    long balance(UUID island) { return ledger.balanceMinor(AccountId.island(island), sky.currency()); }
    CompletableFuture<Long> wallet(UUID actor) { return ledger.balanceAsync(AccountId.player(actor), sky.currency()); }

    long capacity(Island island, boolean vip) {
        BankConfig c = cfg();
        long base = c.capacity();
        if (vip) base = Math.addExact(base, c.vipBonus());
        long limit = sky.modifiers().total(island.id(), IslandGrowthService.BANK_CAPACITY, base);
        return Math.min(ledger.currencies().require(sky.currency()).rules().maxBalanceMinor(), limit);
    }

    private Leg leg(AccountId id, long delta) {
        return leg(id, currency(), delta);
    }

    private Leg leg(AccountId id, CurrencyId coin, long delta) {
        long limit = id.isSystem() ? Long.MAX_VALUE : ledger.currencies().require(coin).rules().maxBalanceMinor();
        return new Leg(id, coin, delta, !id.isSystem(), limit);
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
            if (!ready || !fee.coin().equals(currency())) throw new SkyProblem("errors.economy");
            var legs = new ArrayList<Leg>(2);
            credit(legs, island, fee.net(), capacity(island, vip), balance(island.id()));
            return fee.payout(legs);
        }, io).thenCompose(ledger::submit);
    }

    @Override public CompletableFuture<Void> flushAsync() {
        return CompletableFuture.allOf(ledger.flush(), books.flush());
    }

    CompletableFuture<Integer> confirm(TransferResult.Committed receipt) {
        return ledger.confirm(receipt).thenCompose(ignored -> confirmExpense(receipt)).whenComplete((count, error) -> {
            if (error != null) retryPosting(receipt.txId());
        });
    }

    private void retryPosting(UUID tx) {
        if (!ready) return;
        ledger.retryNotification(tx, () -> {
            if (!ready || !books.postings.pending(tx)) return;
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

    boolean canView(Island island, UUID actor) {
        return ready && island.equals(sky.island(island.id())) && sky.trusted(island.id(), actor)
                && (books.coop(island.id()) || island.sameIsland(sky.member(actor)));
    }

    private SkyService.@Nullable TemplateRank counterRank(UUID id, UUID actor, String permission) {
        return sky.authorizedRank(id, actor, permission, books.coop(id));
    }

    private TransferResult.Committed post(Island island, UUID actor, long amount, Kind kind, List<Leg> legs) {
        UUID tx = UUID.randomUUID();
        var coin = legs.getFirst().currency();
        var permission = kind.counterPermission();
        var rank = permission == null ? null : counterRank(island.id(), actor, permission);
        if (permission != null && rank == null) throw new SkyProblem("errors.access");
        var config = cfg();
        var reservation = kind == Kind.WITHDRAW ? books.reserve(island.id(), actor, amount,
                config.policy().day(System.currentTimeMillis()), config.withdrawalLimit(rank), true) : null;
        if (kind == Kind.WITHDRAW && reservation == null) throw new SkyProblem("addons.budget");
        try {
            if (!books.prepareIntent(tx, island.id(), actor, coin, kind, amount, reservation)) {
                throw new SkyProblem("errors.charge", EconomyError.IDEMPOTENCY_CONFLICT.message());
            }
        } catch (RuntimeException ex) {
            if (reservation != null) books.release(island.id(), actor, reservation);
            throw ex;
        }
        try {
            if (!ready || config != cfg() || !coin.equals(currency())) throw new SkyProblem("errors.stale");
            if (permission != null && !rank.equals(counterRank(island.id(), actor, permission))) throw new SkyProblem("errors.access");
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
        if (books.personal(actor)) return Decision.Direct.INSTANCE;
        var rank = counterRank(id, actor, "sky_bank:spend");
        if (rank == null || balance(id) < amount) return Decision.Direct.INSTANCE;
        return reserveExpense(tx, id, actor, rank, coin, amount);
    }

    private static final Decision.Deny PENDING = new Decision.Deny(EconomyError.STORAGE_BUSY, "Expense already pending");

    private Decision reserveExpense(UUID tx, UUID id, UUID actor, SkyService.TemplateRank rank, CurrencyId coin, long amount) {
        var reservation = books.reserve(id, actor, rank, amount, cfg().policy().day(System.currentTimeMillis()));
        if (reservation == null) return Decision.Direct.INSTANCE;
        boolean prepared;
        try {
            prepared = books.prepareIntent(tx, id, actor, coin, Kind.EXPENSE, amount, reservation);
        } catch (RuntimeException ex) {
            books.release(id, actor, reservation);
            throw ex;
        }
        if (!prepared) {
            books.release(id, actor, reservation);
            return PENDING;
        }
        try {
            if (ready && !books.personal(actor) && rank.equals(counterRank(id, actor, "sky_bank:spend"))) {
                return new Decision.Allow(List.of(leg(AccountId.island(id), coin, -amount), leg(AccountId.SYSTEM_SINK, coin, amount)),
                        () -> retryPosting(tx), () -> reject(tx));
            }
        } catch (RuntimeException failure) {
            reject(tx);
            throw failure;
        }
        reject(tx);
        return new Decision.Deny(EconomyError.ROUTING_REJECTED, "Treasury access changed during reservation");
    }

    @Override
    public long personalIncome(RoutingRequest request) {
        Island island = request.islandId() == null ? null : sky.island(request.islandId());
        if (island == null || !sky.currency().equals(request.currency())) return request.amountMinor();
        return cfg().personalIncome(request, island, sky);
    }

    @Override
    public Decision planIncome(RoutingRequest request, EconomyLedgerService service) {
        Island island = request.islandId() == null ? null : sky.island(request.islandId());
        if (island == null) return Decision.Direct.INSTANCE;
        long share = request.amountMinor() - personalIncome(request);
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
        var posting = reserveCredit(request.context().txId(), island.id(), request.currency());
        if (posting == null) return new Decision.Deny(EconomyError.STORAGE_BUSY, "Island treasury is frozen");
        return new Decision.Allow(legs, posting::close, posting::close);
    }

    CompletableFuture<Void> settle(Island island, String cycle, long delta) {
        if (delta == 0L) return CompletableFuture.completedFuture(null);
        var tx = UUID.nameUUIDFromBytes((cycle + "/" + island.id()).getBytes(StandardCharsets.UTF_8));
        var clearing = delta > 0L ? AccountId.SYSTEM_FAUCET : AccountId.SYSTEM_SINK;
        return ledger.durableReceipt(tx).thenComposeAsync(previous -> {
            if (previous != null) return CompletableFuture.completedFuture(null);
            return ledger.confirm(execute(tx, island.owner(), List.of(leg(clearing, -delta),
                    leg(AccountId.island(island.id()), delta)), delta > 0 ? "interest" : "upkeep"));
        }, io);
    }

    private void requireSettled(UUID id) {
        if (!ready || incomes.containsValue(id) || books.postings.unsettled(id)) throw new SkyProblem("errors.economy");
    }

    @Override public CompletableFuture<Liquidation> liquidation(Island island) {
        requireSettled(island.id());
        boolean refund = cfg().policy().onDelete() == BankConfig.Delete.REFUND_OWNER;
        return balanceAsync(island.id()).thenCompose(amount -> {
            var terms = new Liquidation(currency(), amount, refund);
            if (!refund || amount == 0) return CompletableFuture.completedFuture(terms);
            long limit = ledger.currencies().require(terms.currency()).rules().maxBalanceMinor();
            return wallet(island.owner()).thenApply(current -> {
                if (current > limit - amount) throw new SkyProblem("errors.charge", EconomyError.BALANCE_CAP_EXCEEDED.message());
                return terms;
            });
        });
    }

    @Override public CompletableFuture<Void> liquidate(Island island, Liquidation terms) {
        requireSettled(island.id());
        var coin = terms.currency();
        var account = AccountId.island(island.id());
        ledger.currencies().require(coin);
        var tx = UUID.nameUUIDFromBytes(("retire/" + island.id() + "/" + island.version()).getBytes(StandardCharsets.UTF_8));
        var recipient = terms.refundOwner() ? AccountId.player(island.owner()) : AccountId.SYSTEM_TAX;
        return ledger.balanceAsync(account, coin).thenComposeAsync(amount -> {
            if (amount == 0L && terms.amount() > 0) {
                return ledger.flush().thenCompose(count -> ledger.durableReceipt(tx)).thenAccept(receipt -> {
                    var expected = java.util.Map.of(new BalanceKey(account, coin), -terms.amount(),
                            new BalanceKey(recipient, coin), terms.amount());
                    if (receipt == null || !receipt.deltas().equals(expected)) throw new SkyProblem("errors.stale");
                });
            }
            if (amount != terms.amount()) throw new SkyProblem("errors.stale");
            if (amount == 0) return CompletableFuture.completedFuture(null);
            return ledger.confirm(execute(tx, island.owner(), List.of(leg(account, coin, -amount),
                    leg(recipient, coin, amount)), "retire"));
        }, io).thenCompose(v -> ledger.balanceAsync(account, coin)).thenAccept(left -> {
            if (left != 0) throw new SkyProblem("errors.economy");
        });
    }

    CompletableFuture<Long> adjust(Island island, @Nullable UUID actor, Adjustment op, long amount) {
        return isVipAsync(island.owner()).thenComposeAsync(vip -> {
            UUID tx = UUID.randomUUID();
            var id = AccountId.island(island.id());
            long limit = capacity(island, vip);
            if (amount < 0 || amount == 0 && op != Adjustment.SET) throw new SkyProblem("addons.amount");
            if (op != Adjustment.TAKE && amount > limit) throw new SkyProblem("addons.amount");
            if (op == Adjustment.SET && balance(island.id()) == amount) return CompletableFuture.completedFuture(null);
            TransferResult result = switch (op) {
                case GIVE -> ledger.executeAtomic(new LedgerTransfer(tx, TxChannel.ADMIN, "AetherSky-Bank", actor,
                        List.of(leg(AccountId.SYSTEM_FAUCET, -amount), new Leg(id, currency(), amount, true, limit)), "give"));
                case TAKE -> ledger.executeAtomic(LedgerTransfer.burn(tx, TxChannel.ADMIN, "AetherSky-Bank", actor,
                        id, ledger.currencies().require(currency()), amount, "take"));
                case SET -> ledger.setBalance(tx, "AetherSky-Bank", actor, id, currency(), amount, "set");
            };
            if (result instanceof TransferResult.Rejected denied) throw new SkyProblem("errors.charge", denied.error().message());
            return ledger.confirm((TransferResult.Committed) result);
        }, io).thenCompose(v -> balanceAsync(island.id()));
    }
}
