package com.aether.economy.app;

import com.aether.core.kernel.ReloadReport;
import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;

/**
 * Paper 26.3 native Brigadier administration command tree ({@code /eco give|take|set|log|reload}).
 */
final class EconomyAdminCommands {

    private enum AdjustOp { GIVE, TAKE, SET }

    private final EconomyCommandSupport support;

    EconomyAdminCommands(EconomyCommandSupport support) {
        this.support = support;
    }

    void register(Commands commands) {
        commands.register(
                Commands.literal("eco")
                        .requires(AetherBrigadier.requirePermission("aethereco.admin"))
                        .then(buildAdjustSubcommand(AdjustOp.GIVE))
                        .then(buildAdjustSubcommand(AdjustOp.TAKE))
                        .then(buildAdjustSubcommand(AdjustOp.SET))
                        .then(Commands.literal("log")
                                .then(Commands.argument("target", StringArgumentType.word())
                                        .suggests(AetherBrigadier.suggestOnlinePlayers())
                                        .executes(ctx -> showLog(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "target"), 1))
                                        .then(Commands.argument("page", IntegerArgumentType.integer(1, 500))
                                                .executes(ctx -> showLog(
                                                        ctx.getSource().getSender(),
                                                        StringArgumentType.getString(ctx, "target"),
                                                        IntegerArgumentType.getInteger(ctx, "page")
                                                )))))
                        .then(Commands.literal("reload").executes(ctx -> executeReload(ctx.getSource().getSender())))
                        .build(),
                "Economy administration commands"
        );
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdjustSubcommand(AdjustOp op) {
        return Commands.literal(op.name().toLowerCase(Locale.ROOT))
                .then(Commands.argument("target", StringArgumentType.word())
                        .suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("amount", StringArgumentType.word())
                                .executes(ctx -> executeAdjust(
                                        ctx.getSource().getSender(), op,
                                        StringArgumentType.getString(ctx, "target"),
                                        StringArgumentType.getString(ctx, "amount"), null
                                ))
                                .then(Commands.argument("currency", support.currencyArgument())
                                        .executes(ctx -> executeAdjust(
                                                ctx.getSource().getSender(), op,
                                                StringArgumentType.getString(ctx, "target"),
                                                StringArgumentType.getString(ctx, "amount"),
                                                ctx.getArgument("currency", CurrencySpec.class)
                                        )))));
    }

    private int executeAdjust(CommandSender sender, AdjustOp op, String targetName, String rawAmount, @Nullable CurrencySpec explicit) {
        CurrencySpec spec = explicit != null ? explicit : support.ledger().currencies().primaryVault();
        Long minor = support.parseNonNegativeMinor(sender, rawAmount, spec, op == AdjustOp.SET);
        if (minor == null) return 0;
        UUID actorId = sender instanceof Player p ? p.getUniqueId() : null;
        return support.resolve(sender, targetName, targetId -> {
            AccountId account = AccountId.player(targetId);
            support.reply(sender, support.ledger().submit(() -> adjust(op, actorId, account, spec, minor)), result -> {
                if (result instanceof TransferResult.Committed paid) {
                    long bal = paid.postBalances().get(new TransferResult.BalanceKey(account, spec.id()));
                    support.messages().send(sender, "eco.updated",
                            TextTags.of("target", targetName, "currency", spec.displayName(), "balance", spec.format(bal)));
                } else if (result instanceof TransferResult.Rejected rej) {
                    support.messages().send(sender, "eco.rejected", TextTags.of("reason", rej.error().message()));
                }
            });
        });
    }

    private TransferResult adjust(AdjustOp op, @Nullable UUID actorId, AccountId account, CurrencySpec spec, long minor) {
        UUID id = UUID.randomUUID();
        if (!spec.equals(support.ledger().currencies().find(spec.id()))) {
            return new TransferResult.Rejected(id, com.aether.gameplay.economy.EconomyError.UNKNOWN_CURRENCY, spec.id().code());
        }
        return switch (op) {
            case GIVE -> support.ledger().executeAtomic(LedgerTransfer.mint(id, TxChannel.ADMIN, "AetherEconomy", actorId, account, spec, minor, "eco-give"));
            case TAKE -> support.ledger().executeAtomic(LedgerTransfer.burn(id, TxChannel.ADMIN, "AetherEconomy", actorId, account, spec, minor, "eco-take"));
            case SET -> support.ledger().setBalance(id, "AetherEconomy", actorId, account, spec.id(), minor, "eco-set");
        };
    }

    private int showLog(CommandSender sender, String targetName, int page) {
        return support.resolve(sender, targetName, id -> support.reply(sender, support.reports().playerHistory(id, page, 10), rows -> {
            if (rows.isEmpty()) {
                support.messages().send(sender, "eco.log-empty");
                return;
            }
            support.messages().send(sender, "eco.log-header", TextTags.of("target", targetName, "page", page));
            for (EconomyReportService.LedgerRecord rec : rows) {
                var currency = support.ledger().currencies().find(rec.currency());
                var name = currency == null ? rec.currency().code() : currency.displayName();
                String deltaStr = rec.deltaMinor() >= 0 ? "+" + rec.deltaMinor() : Long.toString(rec.deltaMinor());
                support.messages().send(sender, "eco.log-entry",
                        TextTags.of("channel", rec.meta().channel().message(), "currency", name, "delta", deltaStr),
                        TextTags.of("after", rec.balanceAfterMinor(), "note", rec.meta().note()));
            }
        }));
    }

    private int executeReload(CommandSender sender) {
        support.plugin().reloadComponentsAsync().whenCompleteAsync((report, error) -> {
            if (error != null) {
                support.plugin().getSLF4JLogger().error("Async economy reload failed", error);
                support.messages().send(sender, "common.reload-failed",
                        TextTags.of("phase", "async", "errors", String.valueOf(error.getMessage())));
                return;
            }
            switch (report) {
                case ReloadReport.Success ok ->
                        support.messages().send(sender, "common.reloaded", TextTags.of("count", ok.reloadedCount()));
                case ReloadReport.Failure fail ->
                        support.messages().send(sender, "common.reload-failed",
                                TextTags.of("phase", fail.phase(), "errors", String.join("; ", fail.errors())));
            }
        }, support.plugin().scheduler().replies(sender));
        return 1;
    }
}
