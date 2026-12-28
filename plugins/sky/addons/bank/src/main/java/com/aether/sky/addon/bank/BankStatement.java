package com.aether.sky.addon.bank;

import com.aether.gameplay.economy.EconomyReportService.Direction;
import com.aether.gameplay.economy.EconomyReportService.HistoryFilter;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.api.SkyProblem;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;

record BankStatement(Filter filter, int page) {
    enum Filter {
        ALL("addons.filter-all"), INCOME("addons.filter-income"), EXPENSE("addons.filter-expense"),
        MACHINE("addons.filter-machine"), MINE("addons.filter-mine");

        final String label;

        Filter(String label) { this.label = label; }
    }

    private static final HistoryFilter INCOME = new HistoryFilter(Direction.CREDIT, null, Set.of());
    private static final HistoryFilter EXPENSE = new HistoryFilter(Direction.DEBIT, null, Set.of());
    private static final HistoryFilter MACHINE = new HistoryFilter(Direction.ANY, null, Set.of(TxChannel.MINION, TxChannel.CHEST_SELL));

    static BankStatement parse(String[] args) {
        if (args.length > 3) throw new SkyProblem("errors.invalid");
        try {
            boolean numeric = args.length == 2 && !args[1].isEmpty() && Character.isDigit(args[1].charAt(0));
            Filter filter = args.length == 1 || numeric ? Filter.ALL : Filter.valueOf(args[1].toUpperCase(Locale.ROOT));
            int page = numeric || args.length == 3 ? Integer.parseInt(args[args.length - 1]) : 1;
            if (page < 1) throw new SkyProblem("errors.invalid");
            return new BankStatement(filter, page);
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("errors.invalid");
        }
    }

    HistoryFilter query(UUID viewer) {
        return switch (filter) {
            case ALL -> HistoryFilter.ALL;
            case INCOME -> INCOME;
            case EXPENSE -> EXPENSE;
            case MACHINE -> MACHINE;
            case MINE -> new HistoryFilter(Direction.ANY, viewer, Set.of());
        };
    }
}
