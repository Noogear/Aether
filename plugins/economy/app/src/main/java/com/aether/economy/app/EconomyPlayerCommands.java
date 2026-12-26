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
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.Server;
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
                                    .thenCompose(blocked -> support.ledger().flush().thenApply(v ->
                                            support.messages().render(blocked ? "pay.toggle-on" : "pay.toggle-off"))));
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
            if (sender instanceof Player p) return support.reply(sender, balances(p.getUniqueId(), p.getName(), chosen));
            support.messages().send(sender, "common.player-only");
            return 0;
        }
        if (!sender.hasPermission("aethereco.balance.others") && !(sender instanceof Player p && p.getName().equalsIgnoreCase(targetArg))) {
            support.messages().send(sender, "common.no-permission");
            return 0;
        }
        return support.resolve(sender, targetArg, id -> balances(id, targetArg, chosen));
    }

    private CompletableFuture<Component> balances(UUID id, String name, @Nullable CurrencySpec chosen) {
        var specs = chosen == null ? support.ledger().currencies().all() : List.of(chosen);
        var account = AccountId.player(id);
        var rows = specs.stream().map(spec -> support.ledger().balanceAsync(account, spec.id()).thenApply(amount ->
                support.messages().render("money.balance", TextTags.of("target", name, "currency", spec.displayName(),
                        "balance", spec.format(amount))))).toList();
        return CompletableFuture.allOf(rows.toArray(CompletableFuture[]::new)).thenApply(ignored ->
                Component.join(JoinConfiguration.newlines(), rows.stream().map(CompletableFuture::resultNow).toList()));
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
        UUID payerId = sender.getUniqueId();
        String payer = sender.getName();
        long threshold = configSupplier.get().payConfirmThresholdMinor();
        return support.resolve(sender, targetName, id -> {
            if (id.equals(payerId)) return CompletableFuture.completedFuture(support.messages().render("pay.self-forbidden"));
            if (threshold > 0L && gross >= threshold) {
                support.plugin().scheduler().runOnEntity(sender, () ->
                        sender.showDialog(buildPayConfirmDialog(sender, id, targetName, spec, gross, tax.getAsLong())), null);
                // The confirmation click starts its own payment and reply.
                return CompletableFuture.completedFuture(null);
            }
            return commitPay(payerId, payer, id, targetName, spec, gross, tax.getAsLong());
        });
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
                    if (aud != sender || !sender.isOnline() || !consumed.compareAndSet(false, true)) return;
                    support.reply(sender, commitPay(sender.getUniqueId(), sender.getName(), targetId, targetName, spec, gross, tax));
                }, opts))
                .build();
        ActionButton no = ActionButton.builder(support.messages().render("pay.confirm-no")).build();
        return Dialog.create(factory -> factory.empty().base(base).type(DialogType.confirmation(yes, no)));
    }

    private CompletableFuture<Component> commitPay(
            UUID payerId, String payer, UUID targetId, String targetName, CurrencySpec spec, long gross, long tax
    ) {
        LedgerTransfer tx = LedgerTransfer.pay(UUID.randomUUID(), "AetherEconomy", payerId, targetId, spec, gross, tax, "pay");
        var messages = support.messages();
        var receipt = messages.render("pay.received", TextTags.of("sender", payer, "amount", spec.format(gross - tax)));
        var payment = support.ledger().submit(() -> {
            if (!spec.equals(support.ledger().currencies().find(spec.id()))) {
                return new TransferResult.Rejected(tx.txId(), EconomyError.UNKNOWN_CURRENCY, spec.id().code());
            }
            if (support.ledger().isPayBlocked(targetId)) {
                return new TransferResult.Rejected(tx.txId(), EconomyError.PAY_BLOCKED, targetName);
            }
            return support.ledger().executeAtomic(tx);
        });
        notifyPayee(payment, support.plugin().getServer(), targetId, receipt);
        return payment.thenApply(result -> switch (result) {
            case TransferResult.Committed ignored -> messages.render("pay.sent",
                    TextTags.of("target", targetName, "amount", spec.format(gross), "tax", spec.format(tax)));
            case TransferResult.Rejected rej -> switch (rej.error()) {
                case PAY_BLOCKED -> messages.render("pay.target-blocked", TextTags.of("target", targetName));
                case UNKNOWN_CURRENCY -> messages.render("common.changed");
                default -> messages.render("pay.rejected", TextTags.of("reason", rej.error().message()));
            };
        });
    }

    static void notifyPayee(CompletableFuture<TransferResult> payment, Server server, UUID target, Component receipt) {
        payment.thenAccept(result -> {
            if (result instanceof TransferResult.Committed paid && !paid.idempotentReplay()) {
                try {
                    var receiver = server.getPlayer(target);
                    if (receiver != null) receiver.sendMessage(receipt);
                } catch (RuntimeException failure) {
                    org.slf4j.LoggerFactory.getLogger(EconomyPlayerCommands.class)
                            .error("Failed to deliver payment receipt {}", paid.txId(), failure);
                }
            }
        });
    }

    private int showBaltop(CommandSender sender, @Nullable CurrencySpec explicit, int page) {
        CurrencySpec spec = explicit != null ? explicit : support.ledger().currencies().primaryVault();
        return support.reply(sender, support.reports().leaderboard(spec.id(), page, 10).thenApply(rows -> {
            var messages = support.messages();
            if (rows.isEmpty()) return messages.render("baltop.empty");
            var out = Component.text().append(messages.render("baltop.header", TextTags.of("currency", spec.displayName(), "page", page)));
            int rankBase = (page - 1) * 10 + 1;
            for (int i = 0; i < rows.size(); i++) {
                EconomyReportService.BalanceRow row = rows.get(i);
                String name = row.playerName() != null ? row.playerName() : row.playerId().toString().substring(0, 8);
                out.appendNewline().append(messages.render("baltop.entry",
                        TextTags.of("rank", rankBase + i, "player", name, "balance", spec.format(row.balanceMinor()))));
            }
            return out.build();
        }));
    }
}
