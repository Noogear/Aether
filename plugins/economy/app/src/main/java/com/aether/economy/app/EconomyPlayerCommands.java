package com.aether.economy.app;

import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Paper 26.3 native Brigadier + Adventure player command tree ({@code /money}, {@code /pay}, {@code /baltop}).
 */
final class EconomyPlayerCommands {

    private final Supplier<EconomyConfig> configSupplier;
    private final EconomyCommandSupport support;

    EconomyPlayerCommands(Supplier<EconomyConfig> configSupplier, EconomyCommandSupport support) {
        this.configSupplier = configSupplier;
        this.support = support;
    }

    void register(Commands commands) {
        registerMoney(commands);
        registerPay(commands);
        registerBaltop(commands);
    }

    private void registerMoney(Commands commands) {
        commands.register(
                Commands.literal("money")
                        .executes(ctx -> showBalance(ctx.getSource().getSender(), null, null))
                        .then(Commands.argument("target", StringArgumentType.word())
                                .suggests(AetherBrigadier.suggestOnlinePlayers())
                                .executes(ctx -> showBalance(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "target"), null))
                                .then(Commands.argument("currency", support.currencyArgument())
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
                            UUID id = player.getUniqueId();
                            String name = player.getName();
                            return support.reply(player, support.lane().supply(() -> support.ledger().togglePayBlocked(id, name))
                                    .thenCompose(value -> support.ledger().flush().thenApply(v -> value)),
                                    blocked -> support.messages().send(player, blocked ? "pay.toggle-on" : "pay.toggle-off"));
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
                                        .then(Commands.argument("currency", support.currencyArgument())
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
                        .then(Commands.argument("currency", support.currencyArgument())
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
        if (targetArg == null) {
            if (sender instanceof Player p) return balances(sender, p.getUniqueId(), p.getName(), chosen);
            support.messages().send(sender, "common.player-only");
            return 0;
        }
        if (!sender.hasPermission("aethereco.balance.others") && !(sender instanceof Player p && p.getName().equalsIgnoreCase(targetArg))) {
            support.messages().send(sender, "common.no-permission");
            return 0;
        }
        return support.resolve(sender, targetArg, id -> balances(sender, id, targetArg, chosen));
    }

    private int balances(CommandSender sender, UUID id, String name, @Nullable CurrencySpec chosen) {
        var specs = chosen == null ? support.ledger().currencies().all() : List.of(chosen);
        var account = AccountId.player(id);
        var rows = specs.stream().map(spec -> support.ledger().balanceAsync(account, spec.id())
                .thenApply(amount -> TextTags.of("target", name, "currency", spec.displayName(),
                        "balance", spec.format(amount)))).toList();
        return support.reply(sender, CompletableFuture.allOf(rows.toArray(CompletableFuture[]::new)),
                ignored -> rows.forEach(row -> support.messages().send(sender, "money.balance", row.resultNow())));
    }

    static java.util.OptionalLong payableTax(long gross, int rate) {
        long tax = MoneyMath128.multiplyPpm(gross, rate, MoneyMath128.Rounding.HALF_UP);
        return tax < gross ? java.util.OptionalLong.of(tax) : java.util.OptionalLong.empty();
    }

    private int executePay(Player sender, String targetName, String rawAmount, @Nullable CurrencySpec explicit) {
        CurrencySpec spec = explicit != null ? explicit : support.ledger().currencies().primaryVault();
        if (!spec.rules().payable()) {
            support.messages().send(sender, "pay.not-payable", TextTags.of("currency", spec.displayName()));
            return 0;
        }
        Long gross = support.parseNonNegativeMinor(sender, rawAmount, spec, false);
        if (gross == null) return 0;
        var tax = payableTax(gross, spec.rules().payTaxPpm());
        if (tax.isEmpty()) {
            support.messages().send(sender, "pay.zero-net");
            return 0;
        }
        return support.resolve(sender, targetName, id -> {
            if (id.equals(sender.getUniqueId())) support.messages().send(sender, "pay.self-forbidden");
            else dispatchPay(sender, id, targetName, spec, gross, tax.getAsLong());
        });
    }

    private void dispatchPay(Player sender, UUID targetId, String targetName, CurrencySpec spec, long gross, long tax) {
        long threshold = configSupplier.get().payConfirmThresholdMinor();
        if (threshold > 0L && gross >= threshold) {
            support.plugin().scheduler().runOnEntity(sender, () ->
                    sender.showDialog(buildPayConfirmDialog(sender, targetId, targetName, spec, gross, tax)), null);
            return;
        }
        commitPay(sender, targetId, targetName, spec, gross, tax);
    }

    private Dialog buildPayConfirmDialog(
            Player sender, UUID targetId, String targetName, CurrencySpec spec, long gross, long tax
    ) {
        AtomicBoolean consumed = new AtomicBoolean(false);
        ClickCallback.Options opts = ClickCallback.Options.builder().uses(1).lifetime(Duration.ofMinutes(2)).build();
        DialogBase base = DialogBase.builder(support.messages().render("pay.confirm-title"))
                .body(List.of(DialogBody.plainMessage(support.messages().render("pay.confirm-body",
                        TextTags.of("target", targetName, "amount", spec.format(gross), "tax", spec.format(tax), "net", spec.format(gross - tax))))))
                .canCloseWithEscape(true)
                .pause(false)
                .afterAction(DialogBase.DialogAfterAction.CLOSE)
                .build();
        ActionButton yes = ActionButton.builder(support.messages().render("pay.confirm-yes"))
                .action(DialogAction.customClick((view, aud) -> {
                    if (!consumed.compareAndSet(false, true) || !sender.isOnline()) return;
                    commitPay(sender, targetId, targetName, spec, gross, tax);
                }, opts))
                .build();
        ActionButton no = ActionButton.builder(support.messages().render("pay.confirm-no")).build();
        return Dialog.create(factory -> factory.empty().base(base).type(DialogType.confirmation(yes, no)));
    }

    private void commitPay(Player sender, UUID targetId, String targetName, CurrencySpec spec, long gross, long tax) {
        LedgerTransfer tx = LedgerTransfer.pay(UUID.randomUUID(), "AetherEconomy", sender.getUniqueId(), targetId, spec, gross, tax, "pay");
        String payer = sender.getName();
        var payment = support.ledger().submit(() -> {
            if (!spec.equals(support.ledger().currencies().find(spec.id()))) {
                return new TransferResult.Rejected(tx.txId(), EconomyError.UNKNOWN_CURRENCY, spec.id().code());
            }
            if (support.ledger().isPayBlocked(targetId)) {
                return new TransferResult.Rejected(tx.txId(), EconomyError.PAY_BLOCKED, targetName);
            }
            return support.ledger().executeAtomic(tx);
        });
        notifyPayee(payment, () -> {
            Player receiver = Bukkit.getPlayer(targetId);
            if (receiver != null) support.messages().send(receiver, "pay.received",
                    TextTags.of("sender", payer, "amount", spec.format(gross - tax)));
        });
        support.reply(sender, payment, result -> reportPayOutcome(sender, targetName, spec, gross, tax, result));
    }

    static void notifyPayee(CompletableFuture<TransferResult> payment, Runnable deliver) {
        payment.thenAccept(result -> {
            if (result instanceof TransferResult.Committed paid && !paid.idempotentReplay()) {
                try {
                    deliver.run();
                } catch (RuntimeException failure) {
                    org.slf4j.LoggerFactory.getLogger(EconomyPlayerCommands.class)
                            .error("Failed to deliver payment receipt {}", paid.txId(), failure);
                }
            }
        });
    }

    private void reportPayOutcome(
            Player sender, String targetName, CurrencySpec spec, long gross, long tax, TransferResult result
    ) {
        switch (result) {
            case TransferResult.Committed ignored -> {
                support.messages().send(sender, "pay.sent", TextTags.of("target", targetName, "amount", spec.format(gross), "tax", spec.format(tax)));
            }
            case TransferResult.Rejected rej -> {
                switch (rej.error()) {
                    case PAY_BLOCKED -> support.messages().send(sender, "pay.target-blocked", TextTags.of("target", targetName));
                    case UNKNOWN_CURRENCY -> support.messages().send(sender, "common.changed");
                    default -> support.messages().send(sender, "pay.rejected", TextTags.of("reason", rej.error().message()));
                }
            }
        }
    }

    private int showBaltop(CommandSender sender, @Nullable CurrencySpec explicit, int page) {
        CurrencySpec spec = explicit != null ? explicit : support.ledger().currencies().primaryVault();
        return support.reply(sender, support.reports().leaderboard(spec.id(), page, 10), rows -> {
            if (rows.isEmpty()) {
                support.messages().send(sender, "baltop.empty");
                return;
            }
            support.messages().send(sender, "baltop.header", TextTags.of("currency", spec.displayName(), "page", page));
            int rankBase = (page - 1) * 10 + 1;
            for (int i = 0; i < rows.size(); i++) {
                EconomyReportService.BalanceRow row = rows.get(i);
                String name = row.playerName() != null ? row.playerName() : row.playerId().toString().substring(0, 8);
                support.messages().send(sender, "baltop.entry",
                        TextTags.of("rank", rankBase + i, "player", name, "balance", spec.format(row.balanceMinor())));
            }
        });
    }
}
