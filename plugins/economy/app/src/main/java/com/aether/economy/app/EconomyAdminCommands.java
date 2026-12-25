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
        UUID targetId = support.resolvePlayerUuid(targetName);
        if (targetId == null) {
            support.messages().send(sender, "common.unknown-player", TextTags.of("player", targetName));
            return 0;
        }
        CurrencySpec spec = explicit != null ? explicit : support.ledger().currencies().primaryVault();
        Long minor = support.parseNonNegativeMinor(sender, rawAmount, spec, op == AdjustOp.SET);
        if (minor == null) return 0;
        UUID actorId = sender instanceof Player p ? p.getUniqueId() : null;
        AccountId account = AccountId.player(targetId);
        TransferResult res = switch (op) {
            case GIVE -> support.ledger().executeAtomic(LedgerTransfer.mint(UUID.randomUUID(), TxChannel.ADMIN, "AetherEconomy", actorId, account, spec, minor, "eco-give"));
            case TAKE -> support.ledger().executeAtomic(LedgerTransfer.burn(UUID.randomUUID(), TxChannel.ADMIN, "AetherEconomy", actorId, account, spec, minor, "eco-take"));
            case SET -> support.ledger().setBalance(UUID.randomUUID(), "AetherEconomy", actorId, account, spec.id(), minor, "eco-set");
        };
        return switch (res) {
            case TransferResult.Committed ignored -> {
                long bal = support.ledger().balanceMinor(account, spec.id());
                support.messages().send(sender, "eco.updated", TextTags.of("target", targetName, "currency", spec.displayName(), "balance", spec.format(bal)));
                yield 1;
            }
            case TransferResult.Rejected rej -> {
                support.messages().send(sender, "eco.rejected", TextTags.of("reason", rej.error().name()));
                yield 0;
            }
        };
    }

    private int showLog(CommandSender sender, String targetName, int page) {
        UUID targetId = support.resolvePlayerUuid(targetName);
        if (targetId == null) {
            support.messages().send(sender, "common.unknown-player", TextTags.of("player", targetName));
            return 0;
        }
        support.reports().playerHistory(targetId, page, 10).thenAccept(rows -> {
            if (rows.isEmpty()) {
                support.messages().send(sender, "eco.log-empty");
                return;
            }
            support.messages().send(sender, "eco.log-header", TextTags.of("target", targetName, "page", page));
            for (EconomyReportService.LedgerRecord rec : rows) {
                String deltaStr = rec.deltaMinor() >= 0 ? "+" + rec.deltaMinor() : Long.toString(rec.deltaMinor());
                support.messages().send(sender, "eco.log-entry",
                        TextTags.of("channel", rec.meta().channel().name(), "currency", rec.currency().code(), "delta", deltaStr),
                        TextTags.of("after", rec.balanceAfterMinor(), "note", rec.meta().note()));
            }
        }).exceptionally(ex -> {
            support.plugin().getSLF4JLogger().error("Failed querying economy audit history for {}", targetName, ex);
            return null;
        });
        return 1;
    }

    private int executeReload(CommandSender sender) {
        support.plugin().reloadComponentsAsync().whenComplete((report, error) -> {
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
        });
        return 1;
    }
}
