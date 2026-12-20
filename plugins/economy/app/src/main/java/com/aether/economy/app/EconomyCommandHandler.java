package com.aether.economy.app;

import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.TextTags;
import com.aether.engine.ui.QuickDialogs;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Paper 26.3 native Brigadier + Adventure player command assembly ({@code /money}, {@code /pay}, {@code /baltop}).
 */
final class EconomyCommandHandler {

    private final AetherEconomyPlugin plugin;
    private final Supplier<EconomyConfig> configSupplier;
    private final EconomyLedgerService ledger;
    private final EconomyReportService reports;
    private final MessageCatalog messages;
    private final EconomyAdminCommands adminCommands;

    EconomyCommandHandler(
            AetherEconomyPlugin plugin,
            Supplier<EconomyConfig> configSupplier,
            EconomyLedgerService ledger,
            EconomyReportService reports,
            MessageCatalog messages
    ) {
        this.plugin = plugin;
        this.configSupplier = configSupplier;
        this.ledger = ledger;
        this.reports = reports;
        this.messages = messages;
        this.adminCommands = new EconomyAdminCommands(plugin, ledger, reports, messages, this);
    }

    void registerAll() {
        AetherBrigadier.register(plugin, commands -> {
            registerMoney(commands);
            registerPay(commands);
            registerBaltop(commands);
            adminCommands.register(commands);
        });
    }

    CustomArgumentType<CurrencySpec, String> currencyArgument() {
        return AetherBrigadier.wordArgument(
                raw -> ledger.currencies().find(raw).orElse(null),
                raw -> messages.render("common.unknown-currency", TextTags.of("currency", raw)),
                this::currencyKeys
        );
    }

    private void registerMoney(Commands commands) {
        commands.register(
                Commands.literal("money")
                        .executes(ctx -> showBalance(ctx.getSource().getSender(), null, null))
                        .then(Commands.argument("target", StringArgumentType.word())
                                .suggests(AetherBrigadier.suggestOnlinePlayers())
                                .executes(ctx -> showBalance(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "target"), null))
                                .then(Commands.argument("currency", currencyArgument())
                                        .executes(ctx -> showBalance(
                                                ctx.getSource().getSender(),
                                                StringArgumentType.getString(ctx, "target"),
                                                ctx.getArgument("currency", CurrencySpec.class)
                                        ))))
                        .build(),
                "Check currency balances"
        );
    }

    private void registerPay(Commands commands) {
        commands.register(
                Commands.literal("pay")
                        .requires(AetherBrigadier.requirePlayerWithPermission("aethereco.pay"))
                        .then(Commands.literal("toggle").executes(ctx -> {
                            Player player = (Player) ctx.getSource().getSender();
                            boolean blocked = ledger.togglePayBlocked(player.getUniqueId(), player.getName());
                            messages.send(player, blocked ? "pay.toggle-on" : "pay.toggle-off");
                            return 1;
                        }))
                        .then(Commands.argument("target", StringArgumentType.word())
                                .suggests(AetherBrigadier.suggestOnlinePlayers())
                                .then(Commands.argument("amount", StringArgumentType.word())
                                        .executes(ctx -> executePay(
                                                (Player) ctx.getSource().getSender(),
                                                StringArgumentType.getString(ctx, "target"),
                                                StringArgumentType.getString(ctx, "amount"),
                                                null
                                        ))
                                        .then(Commands.argument("currency", currencyArgument())
                                                .executes(ctx -> executePay(
                                                        (Player) ctx.getSource().getSender(),
                                                        StringArgumentType.getString(ctx, "target"),
                                                        StringArgumentType.getString(ctx, "amount"),
                                                        ctx.getArgument("currency", CurrencySpec.class)
                                                )))))
                        .build(),
                "Transfer currency to another player"
        );
    }

    private void registerBaltop(Commands commands) {
        commands.register(
                Commands.literal("baltop")
                        .executes(ctx -> showBaltop(ctx.getSource().getSender(), null, 1))
                        .then(Commands.argument("currency", currencyArgument())
                                .executes(ctx -> showBaltop(ctx.getSource().getSender(), ctx.getArgument("currency", CurrencySpec.class), 1))
                                .then(Commands.argument("page", IntegerArgumentType.integer(1, 500))
                                        .executes(ctx -> showBaltop(
                                                ctx.getSource().getSender(),
                                                ctx.getArgument("currency", CurrencySpec.class),
                                                IntegerArgumentType.getInteger(ctx, "page")
                                        ))))
                        .build(),
                "View top currency balances"
        );
    }

    private int showBalance(CommandSender sender, @Nullable String targetArg, @Nullable CurrencySpec chosen) {
        UUID targetId = resolveTargetUuid(sender, targetArg);
        if (targetId == null) return 0;
        String displayTarget = targetArg != null ? targetArg : sender.getName();
        var specs = chosen != null ? List.of(chosen) : ledger.currencies().all();
        AccountId account = AccountId.player(targetId);
        for (CurrencySpec spec : specs) {
            long bal = ledger.balanceMinor(account, spec.id());
            messages.send(sender, "money.balance",
                    TextTags.of("target", displayTarget, "currency", spec.displayName(), "balance", spec.format(bal)));
        }
        return 1;
    }

    private int executePay(Player sender, String targetName, String rawAmount, @Nullable CurrencySpec explicit) {
        UUID targetId = resolvePlayerUuid(targetName);
        if (targetId == null) {
            messages.send(sender, "common.unknown-player", TextTags.of("player", targetName));
            return 0;
        }
        if (targetId.equals(sender.getUniqueId())) {
            messages.send(sender, "pay.self-forbidden");
            return 0;
        }
        CurrencySpec spec = explicit != null ? explicit : ledger.currencies().primaryVault();
        if (!spec.payable()) {
            messages.send(sender, "pay.not-payable", TextTags.of("currency", spec.displayName()));
            return 0;
        }
        if (ledger.isPayBlocked(targetId)) {
            messages.send(sender, "pay.target-blocked", TextTags.of("target", targetName));
            return 0;
        }
        Long gross = parseNonNegativeMinor(sender, rawAmount, spec, false);
        if (gross == null) return 0;
        long tax = MoneyMath128.multiplyPpm(gross, spec.payTaxPpm(), MoneyMath128.Rounding.HALF_UP);
        return dispatchPay(sender, targetId, targetName, spec, gross, tax);
    }

    private int dispatchPay(Player sender, UUID targetId, String targetName, CurrencySpec spec, long gross, long tax) {
        long threshold = configSupplier.get().payConfirmThresholdMinor();
        if (threshold > 0L && gross >= threshold) {
            QuickDialogs.showConfirm(
                    sender,
                    messages.render("pay.confirm-title"),
                    List.of(messages.render("pay.confirm-body",
                            TextTags.of("target", targetName, "amount", spec.format(gross), "tax", spec.format(tax), "net", spec.format(gross - tax)))),
                    messages.render("pay.confirm-yes"),
                    messages.render("pay.confirm-no"),
                    ignored -> {
                        if (!sender.isOnline()) return;
                        if (ledger.isPayBlocked(targetId)) {
                            messages.send(sender, "pay.target-blocked", TextTags.of("target", targetName));
                            return;
                        }
                        commitPay(sender, targetId, targetName, spec, gross, tax);
                    }
            );
            return 1;
        }
        return commitPay(sender, targetId, targetName, spec, gross, tax);
    }

    private int commitPay(Player sender, UUID targetId, String targetName, CurrencySpec spec, long gross, long tax) {
        LedgerTransfer tx = LedgerTransfer.pay(UUID.randomUUID(), "AetherEconomy", sender.getUniqueId(), targetId, spec, gross, tax, "pay");
        return reportPayOutcome(sender, targetId, targetName, spec, gross, tax, ledger.executeAtomic(tx));
    }

    private int reportPayOutcome(
            Player sender, UUID targetId, String targetName, CurrencySpec spec,
            long gross, long tax, TransferResult result
    ) {
        return switch (result) {
            case TransferResult.Committed ignored -> {
                messages.send(sender, "pay.sent", TextTags.of("target", targetName, "amount", spec.format(gross), "tax", spec.format(tax)));
                Player receiver = Bukkit.getPlayer(targetId);
                if (receiver != null) {
                    messages.send(receiver, "pay.received", TextTags.of("sender", sender.getName(), "amount", spec.format(gross - tax)));
                }
                yield 1;
            }
            case TransferResult.Rejected rej -> {
                messages.send(sender, "pay.rejected", TextTags.of("reason", rej.error().name()));
                yield 0;
            }
        };
    }

    private int showBaltop(CommandSender sender, @Nullable CurrencySpec explicit, int page) {
        CurrencySpec spec = explicit != null ? explicit : ledger.currencies().primaryVault();
        reports.leaderboard(spec.id(), page, 10).thenAccept(rows -> {
            if (rows.isEmpty()) {
                messages.send(sender, "baltop.empty");
                return;
            }
            messages.send(sender, "baltop.header", TextTags.of("currency", spec.displayName(), "page", page));
            int rankBase = (page - 1) * 10 + 1;
            for (int i = 0; i < rows.size(); i++) {
                EconomyReportService.BalanceRow row = rows.get(i);
                String name = row.playerName() != null ? row.playerName() : row.playerId().toString().substring(0, 8);
                messages.send(sender, "baltop.entry",
                        TextTags.of("rank", rankBase + i, "player", name, "balance", spec.format(row.balanceMinor())));
            }
        }).exceptionally(ex -> {
            plugin.getSLF4JLogger().error("Failed querying economy leaderboard for {}", spec.id().code(), ex);
            return null;
        });
        return 1;
    }

    private @Nullable UUID resolveTargetUuid(CommandSender sender, @Nullable String targetArg) {
        if (targetArg == null) {
            if (sender instanceof Player self) return self.getUniqueId();
            messages.send(sender, "common.player-only");
            return null;
        }
        if (!sender.hasPermission("aethereco.balance.others") && !(sender instanceof Player p && p.getName().equalsIgnoreCase(targetArg))) {
            messages.send(sender, "common.no-permission");
            return null;
        }
        UUID found = resolvePlayerUuid(targetArg);
        if (found == null) {
            messages.send(sender, "common.unknown-player", TextTags.of("player", targetArg));
        }
        return found;
    }

    @Nullable UUID resolvePlayerUuid(String name) {
        Player online = Bukkit.getPlayerExact(name);
        return online != null ? online.getUniqueId() : ledger.findPlayerByName(name);
    }

    @Nullable Long parseNonNegativeMinor(CommandSender sender, String raw, CurrencySpec spec, boolean allowZero) {
        try {
            long value = MoneyMath128.parseMinor(raw, spec.scale());
            if (!allowZero && value <= 0L) {
                messages.send(sender, "common.invalid-amount", TextTags.of("amount", raw));
                return null;
            }
            return value;
        } catch (IllegalArgumentException | ArithmeticException ex) {
            messages.send(sender, "common.invalid-amount", TextTags.of("amount", raw));
            return null;
        }
    }

    List<String> currencyKeys() {
        List<String> keys = new ArrayList<>();
        for (CurrencySpec spec : ledger.currencies().all()) {
            keys.add(spec.id().code());
        }
        return keys;
    }
}
