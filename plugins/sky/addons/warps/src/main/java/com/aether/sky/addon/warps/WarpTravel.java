package com.aether.sky.addon.warps;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.common.PasswordHash;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class WarpTravel {
    private final SkyService sky;
    private final WarpsPlugin plugin;
    private final WarpStore store;
    private final int tax;
    private final KeyedCoalescer.SingleFlight<UUID> travelers = new KeyedCoalescer.SingleFlight<>();

    WarpTravel(WarpsPlugin plugin, SkyService sky, WarpStore store, int tax) {
        this.plugin = plugin;
        this.sky = sky;
        this.store = store;
        if (tax < 0 || tax >= 1_000_000) throw new IllegalArgumentException("tax-ppm");
        this.tax = tax;
    }

    boolean visible(UUID actor, Warp w) {
        Island island = sky.island(w.island());
        if (island == null || sky.banned(island.id(), actor)) return false;
        if (island.equals(sky.member(actor))) return true;
        return !island.locked() && w.access().open(actor, System.currentTimeMillis());
    }

    void offer(Player player, Warp w) {
        if (!visible(player.getUniqueId(), w)) throw new SkyProblem("addons.ineligible");
        sky.views().open(player, "travel", Map.of("id", w.id().toString(), "label", w.listing().label(),
                "version", String.valueOf(w.revision()), "category", w.listing().category(),
                "price", String.valueOf(w.listing().price()), "tax", String.valueOf(tax / 10000.0)));
    }

    void submit(Player player, Map<String, String> fields) {
        UUID actor = player.getUniqueId();
        Warp w = store.require(fields.get("id"));
        w.checkRevision(fields.get("version"));
        var island = sky.island(w.island());
        if (island == null || !visible(actor, w)) throw new SkyProblem("addons.ineligible");
        String hash = w.access().hash();
        sky.commands().done(player, travelers.run(actor, () -> {
            var auth = hash.isEmpty() || island.equals(sky.member(actor)) ? CompletableFuture.completedFuture(true)
                    : plugin.get(PasswordHash.class).verify(fields.getOrDefault("password", ""), hash);
            return auth.thenCompose(valid -> {
                if (!valid) throw new SkyProblem("addons.password");
                if (store.require(w.id().toString()).revision() != w.revision() || !visible(actor, w)) throw new SkyProblem("addons.stale");
                return travel(player, island, w);
            });
        }));
    }

    private CompletableFuture<Void> travel(Player p, Island island, Warp w) {
        UUID actor = p.getUniqueId();
        long fee = island.equals(sky.member(actor)) ? 0 : w.listing().price();
        return sky.spend(actor, null, fee, "warp/" + w.id(), () ->
                sky.visit(p, island, w.spot().location(sky), () -> {
                    var latest = store.entries.get(w.id());
                    if (latest == null || latest.revision() != w.revision() || !visible(actor, latest)) throw new SkyProblem("addons.stale");
                    return true;
                }).thenCompose(ok -> {
                    if (!ok) throw new SkyProblem("cancelled");
                    if (fee == 0) return CompletableFuture.completedFuture(null);
                    return settle(island, actor, fee);
                })).thenRun(() -> store.visited(w.id()).exceptionally(ex -> {
            plugin.getSLF4JLogger().error("Warp statistics", ex);
            return null;
        }));
    }

    private CompletableFuture<Void> settle(Island island, UUID actor, long fee) {
        UUID tx = UUID.randomUUID();
        var bank = AetherServiceHub.find(IslandBankService.class);
        if (bank != null) return bank.creditPrepaid(tx, island, actor, fee, tax).thenAccept(WarpTravel::check);
        return plugin.io(BackgroundIoExecutor.IoDomain.DATABASE).run(() -> {
            var ledger = AetherServiceHub.require(EconomyLedgerService.class);
            var coin = CurrencyId.COINS;
            long levy = MoneyMath128.multiplyPpm(fee, tax, MoneyMath128.Rounding.FLOOR);
            var legs = new ArrayList<LedgerTransfer.Leg>();
            legs.add(new LedgerTransfer.Leg(AccountId.SYSTEM_SINK, coin, -fee, false, Long.MAX_VALUE));
            if (levy > 0) legs.add(new LedgerTransfer.Leg(AccountId.SYSTEM_TAX, coin, levy, false, Long.MAX_VALUE));
            legs.add(new LedgerTransfer.Leg(AccountId.player(island.owner()), coin, fee - levy, true,
                    ledger.currencies().require(coin).rules().maxBalanceMinor()));
            check(ledger.executeAtomic(new LedgerTransfer(tx, TxChannel.ISLAND_BANK, "AetherSky-Warps", actor, legs, "warp")));
            try {
                sky.notifyPlayer(island.owner(), "addons.warped", fee - levy);
            } catch (RuntimeException ex) {
                plugin.getSLF4JLogger().warn("Could not queue warp receipt", ex);
            }
        });
    }

    private static void check(TransferResult result) {
        if (!result.isCommitted()) throw new SkyProblem("errors.economy");
    }
}
