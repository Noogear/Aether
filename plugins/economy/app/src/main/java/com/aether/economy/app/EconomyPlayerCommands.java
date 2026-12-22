package com.aether.economy.app;

import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencySpec;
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
                            boolean blocked = support.ledger().togglePayBlocked(player.getUniqueId(), player.getName());
                            support.messages().send(player, blocked ? "pay.toggle-on" : "pay.toggle-off");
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
        UUID targetId = resolveTargetUuid(sender, targetArg);
        if (targetId == null) return 0;
        String displayTarget = targetArg != null ? targetArg : sender.getName();
        var specs = chosen != null ? List.of(chosen) : support.ledger().currencies().all();
        AccountId account = AccountId.player(targetId);
        for (CurrencySpec spec : specs) {
            long bal = support.ledger().balanceMinor(account, spec.id());
            support.messages().send(sender, "money.balance",
                    TextTags.of("target", displayTarget, "currency", spec.displayName(), "balance", spec.format(bal)));
        }
        return 1;
    }

    private int executePay(Player sender, String targetName, String rawAmount, @Nullable CurrencySpec explicit) {
        UUID targetId = support.resolvePlayerUuid(targetName);
        if (targetId == null) {
            support.messages().send(sender, "common.unknown-player", TextTags.of("player", targetName));
            return 0;
        }
        if (targetId.equals(sender.getUniqueId())) {
            support.messages().send(sender, "pay.self-forbidden");
            return 0;
        }
        CurrencySpec spec = explicit != null ? explicit : support.ledger().currencies().primaryVault();
        if (!spec.rules().payable()) {
            support.messages().send(sender, "pay.not-payable", TextTags.of("currency", spec.displayName()));
            return 0;
        }
        if (support.ledger().isPayBlocked(targetId)) {
            support.messages().send(sender, "pay.target-blocked", TextTags.of("target", targetName));
            return 0;
        }
        Long gross = support.parseNonNegativeMinor(sender, rawAmount, spec, false);
        if (gross == null) return 0;
        long tax = MoneyMath128.multiplyPpm(gross, spec.rules().payTaxPpm(), MoneyMath128.Rounding.HALF_UP);
        return dispatchPay(sender, targetId, targetName, spec, gross, tax);
    }

    private int dispatchPay(Player sender, UUID targetId, String targetName, CurrencySpec spec, long gross, long tax) {
        long threshold = configSupplier.get().payConfirmThresholdMinor();
        if (threshold > 0L && gross >= threshold) {
            sender.showDialog(buildPayConfirmDialog(sender, targetId, targetName, spec, gross, tax));
            return 1;
        }
        return commitPay(sender, targetId, targetName, spec, gross, tax);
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
                    if (support.ledger().isPayBlocked(targetId)) {
                        support.messages().send(sender, "pay.target-blocked", TextTags.of("target", targetName));
                        return;
                    }
                    commitPay(sender, targetId, targetName, spec, gross, tax);
                }, opts))
                .build();
        ActionButton no = ActionButton.builder(support.messages().render("pay.confirm-no")).build();
        return Dialog.create(factory -> factory.empty().base(base).type(DialogType.confirmation(yes, no)));
    }

    private int commitPay(Player sender, UUID targetId, String targetName, CurrencySpec spec, long gross, long tax) {
        LedgerTransfer tx = LedgerTransfer.pay(UUID.randomUUID(), "AetherEconomy", sender.getUniqueId(), targetId, spec, gross, tax, "pay");
        return reportPayOutcome(sender, targetId, targetName, spec, gross, tax, support.ledger().executeAtomic(tx));
    }

    private int reportPayOutcome(
            Player sender, UUID targetId, String targetName, CurrencySpec spec,
            long gross, long tax, TransferResult result
    ) {
        return switch (result) {
            case TransferResult.Committed ignored -> {
                support.messages().send(sender, "pay.sent", TextTags.of("target", targetName, "amount", spec.format(gross), "tax", spec.format(tax)));
                Player receiver = Bukkit.getPlayer(targetId);
                if (receiver != null) {
                    support.messages().send(receiver, "pay.received", TextTags.of("sender", sender.getName(), "amount", spec.format(gross - tax)));
                }
                yield 1;
            }
            case TransferResult.Rejected rej -> {
                support.messages().send(sender, "pay.rejected", TextTags.of("reason", rej.error().name()));
                yield 0;
            }
        };
    }

    private int showBaltop(CommandSender sender, @Nullable CurrencySpec explicit, int page) {
        CurrencySpec spec = explicit != null ? explicit : support.ledger().currencies().primaryVault();
        support.reports().leaderboard(spec.id(), page, 10).thenAccept(rows -> {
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
        }).exceptionally(ex -> {
            support.plugin().getSLF4JLogger().error("Failed querying economy leaderboard for {}", spec.id().code(), ex);
            return null;
        });
        return 1;
    }

    private @Nullable UUID resolveTargetUuid(CommandSender sender, @Nullable String targetArg) {
        if (targetArg == null) {
            if (sender instanceof Player self) return self.getUniqueId();
            support.messages().send(sender, "common.player-only");
            return null;
        }
        if (!sender.hasPermission("aethereco.balance.others") && !(sender instanceof Player p && p.getName().equalsIgnoreCase(targetArg))) {
            support.messages().send(sender, "common.no-permission");
            return null;
        }
        UUID found = support.resolvePlayerUuid(targetArg);
        if (found == null) {
            support.messages().send(sender, "common.unknown-player", TextTags.of("player", targetArg));
        }
        return found;
    }
}
