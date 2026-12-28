package com.aether.sky.addon.bank;

import com.aether.engine.text.CompiledNamespace;
import com.aether.gameplay.economy.EconomyReportService.IslandBalance;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyPlaceholders;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntMaps;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

final class BankRanking {
    record Snapshot(List<IslandBalance> rows, Object2IntMap<UUID> ranks) {
        int position(UUID id) { return ranks.getInt(id); }

        long balance(UUID id) {
            int rank = position(id);
            return rank == 0 ? 0 : rows.get(rank - 1).balanceMinor();
        }

        static Snapshot build(List<IslandBalance> rows, SkyService sky) {
            List<IslandBalance> visible = new ArrayList<>(rows.size());
            var ranks = new Object2IntOpenHashMap<UUID>(rows.size());
            for (var row : rows) {
                if (sky.island(row.island()) == null) continue;
                visible.add(row);
                ranks.put(row.island(), visible.size());
            }
            return new Snapshot(List.copyOf(visible), Object2IntMaps.unmodifiable(ranks));
        }
    }

    private final SkyService sky;
    private final Supplier<@Nullable Treasury> active;
    private volatile Snapshot snapshot = new Snapshot(List.of(), Object2IntMaps.emptyMap());

    BankRanking(SkyService sky, Supplier<@Nullable Treasury> active) {
        this.sky = sky;
        this.active = active;
    }


    void publish(List<IslandBalance> rows) {
        snapshot = Snapshot.build(rows, sky);
    }

    CompiledNamespace placeholders() {
        return CompiledNamespace.builder("bank")
                .exact("island_balance", SkyPlaceholders.member(sky, "0", i -> sky.formatPlainMoney(balance(i))))
                .exact("island_formatted", SkyPlaceholders.member(sky, "0", i -> sky.formatMoney(balance(i))))
                .exact("island_cap", SkyPlaceholders.member(sky, "0", i -> sky.formatPlainMoney(capacity(i))))
                .exact("island_cap_percent", SkyPlaceholders.member(sky, "0", this::percentage))
                .exact("island_rank", SkyPlaceholders.member(sky, "0", i -> Integer.toString(snapshot.position(i.id()))))
                .prefix("top_", SkyPlaceholders.ranked(this::top)).build();
    }

    private long balance(Island island) {
        Treasury bank = active.get();
        if (bank == null) return 0L;
        Long amount = bank.cachedBalance(island.id());
        return amount == null ? snapshot.balance(island.id()) : amount;
    }

    private long capacity(Island island) {
        Treasury bank = active.get();
        if (bank == null) return 0;
        var future = bank.isVipAsync(island.owner());
        boolean hasBonus = future.state() == java.util.concurrent.Future.State.SUCCESS && future.resultNow();
        return bank.capacity(island, hasBonus);
    }

    private String percentage(Island island) {
        long cap = capacity(island);
        if (cap <= 0L) return "0";
        return Long.toString(Math.min(100, Math.round(balance(island) * 100.0 / cap)));
    }

    private @Nullable String top(int rank, String field) {
        var rows = snapshot.rows();
        if (rank > rows.size() || active.get() == null) return "";
        var row = rows.get(rank - 1);
        var island = sky.island(row.island());
        if (island == null) return "";
        return switch (field) {
            case "name" -> island.name();
            case "balance" -> sky.formatPlainMoney(row.balanceMinor());
            default -> null;
        };
    }

    void show(Player player) {
        var rows = snapshot.rows();
        player.sendMessage(sky.message("addons.bank-top"));
        for (int i = 0; i < Math.min(rows.size(), 10); i++) {
            var row = rows.get(i);
            var island = sky.island(row.island());
            if (island != null) player.sendMessage(sky.message("addons.bank-rank", i + 1, island.displayName(), sky.formatMoney(row.balanceMinor())));
        }
    }
}
