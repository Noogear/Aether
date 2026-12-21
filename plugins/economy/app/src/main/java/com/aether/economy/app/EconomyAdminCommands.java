package com.aether.economy.app;

import com.aether.core.kernel.ReloadReport;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyLedgerService;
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

import java.util.UUID;

/**
 * Paper 26.3 native Brigadier administration command tree ({@code /eco give|take|set|log|reload}).
 */
final class EconomyAdminCommands {

    private final AetherEconomyPlugin plugin;
    private final EconomyLedgerService ledger;
    private final EconomyReportService reports;
    private final MessageCatalog messages;
    private final EconomyCommandHandler shared;

    EconomyAdminCommands(
            AetherEconomyPlugin plugin,
            EconomyLedgerService ledger,
            EconomyReportService reports,
            MessageCatalog messages,
            EconomyCommandHandler shared
    ) {
        this.plugin = plugin;
        this.ledger = ledger;
        this.reports = reports;
        this.messages = messages;
        this.shared = shared;
    }

    void register(Commands commands) {
        commands.register(
                Commands.literal("eco")
                        .requires(AetherBrigadier.requirePermission("aethereco.admin"))
                        .then(buildAdjustSubcommand("give"))
                        .then(buildAdjustSubcommand("take"))
                        .then(buildAdjustSubcommand("set"))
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

    private LiteralArgumentBuilder<CommandSourceStack> buildAdjustSubcommand(String action) {
        return Commands.literal(action)
                .then(Commands.argument("target", StringArgumentType.word())
                        .suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("amount", StringArgumentType.word())
                                .executes(ctx -> executeAdjust(
                                        ctx.getSource().getSender(), action,
                                        StringArgumentType.getString(ctx, "target"),
                                        StringArgumentType.getString(ctx, "amount"), null
                                ))
                                .then(Commands.argument("currency", shared.currencyArgument())
                                        .executes(ctx -> executeAdjust(
                                                ctx.getSource().getSender(), action,
                                                StringArgumentType.getString(ctx, "target"),
                                                StringArgumentType.getString(ctx, "amount"),
                                                ctx.getArgument("currency", CurrencySpec.class)
                                        )))));
    }

    private int executeAdjust(CommandSender sender, String action, String targetName, String rawAmount, @Nullable CurrencySpec explicit) {
        UUID targetId = shared.resolvePlayerUuid(targetName);
        if (targetId == null) {
            messages.send(sender, "common.unknown-player", TextTags.of("player", targetName));
            return 0;
        }
        CurrencySpec spec = explicit != null ? explicit : ledger.currencies().primaryVault();
        Long minor = shared.parseNonNegativeMinor(sender, rawAmount, spec, "set".equals(action));
        if (minor == null) return 0;
        UUID actorId = sender instanceof Player p ? p.getUniqueId() : null;
        AccountId account = AccountId.player(targetId);
        TransferResult res = switch (action) {
            case "give" -> ledger.executeAtomic(LedgerTransfer.mint(UUID.randomUUID(), TxChannel.ADMIN, "AetherEconomy", actorId, account, spec, minor, "eco-give"));
            case "take" -> ledger.executeAtomic(LedgerTransfer.burn(UUID.randomUUID(), TxChannel.ADMIN, "AetherEconomy", actorId, account, spec, minor, "eco-take"));
            default -> ledger.setBalance(UUID.randomUUID(), "AetherEconomy", actorId, account, spec.id(), minor, "eco-set");
        };
        return switch (res) {
            case TransferResult.Committed ignored -> {
                long bal = ledger.balanceMinor(account, spec.id());
                messages.send(sender, "eco.updated", TextTags.of("target", targetName, "currency", spec.displayName(), "balance", spec.format(bal)));
                yield 1;
            }
            case TransferResult.Rejected rej -> {
                messages.send(sender, "eco.rejected", TextTags.of("reason", rej.error().name()));
                yield 0;
            }
        };
    }

    private int showLog(CommandSender sender, String targetName, int page) {
        UUID targetId = shared.resolvePlayerUuid(targetName);
        if (targetId == null) {
            messages.send(sender, "common.unknown-player", TextTags.of("player", targetName));
            return 0;
        }
        reports.playerHistory(targetId, page, 10).thenAccept(rows -> {
            if (rows.isEmpty()) {
                messages.send(sender, "eco.log-empty");
                return;
            }
            messages.send(sender, "eco.log-header", TextTags.of("target", targetName, "page", page));
            for (EconomyReportService.LedgerRecord rec : rows) {
                String deltaStr = rec.deltaMinor() >= 0 ? "+" + rec.deltaMinor() : Long.toString(rec.deltaMinor());
                messages.send(sender, "eco.log-entry",
                        TextTags.of("channel", rec.meta().channel().name(), "currency", rec.currency().code(), "delta", deltaStr),
                        TextTags.of("after", rec.balanceAfterMinor(), "note", rec.meta().note()));
            }
        }).exceptionally(ex -> {
            plugin.getSLF4JLogger().error("Failed querying economy audit history for {}", targetName, ex);
            return null;
        });
        return 1;
    }

    private int executeReload(CommandSender sender) {
        plugin.reloadComponentsAsync().whenComplete((report, error) -> {
            if (error != null) {
                plugin.getSLF4JLogger().error("Async economy reload failed", error);
                messages.send(sender, "common.reload-failed",
                        TextTags.of("phase", "async", "errors", String.valueOf(error.getMessage())));
                return;
            }
            switch (report) {
                case ReloadReport.Success ok ->
                        messages.send(sender, "common.reloaded", TextTags.of("count", ok.reloadedCount()));
                case ReloadReport.Failure fail ->
                        messages.send(sender, "common.reload-failed",
                                TextTags.of("phase", fail.phase(), "errors", String.join("; ", fail.errors())));
            }
        });
        return 1;
    }
}
