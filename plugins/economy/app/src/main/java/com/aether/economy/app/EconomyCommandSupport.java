package com.aether.economy.app;

import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.MoneyMath128;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.TransferResult;

/**
 * Shared command parsing and resolution utilities used unidirectionally by
 * {@link EconomyPlayerCommands} and {@link EconomyAdminCommands}.
 */
record EconomyCommandSupport(
        AetherEconomyPlugin plugin,
        MemoryBackedLedger ledger,
        EconomyReportService reports,
        MessageCatalog messages,
        BackgroundIoExecutor lane
) {
    CustomArgumentType<CurrencySpec, String> currencyArgument() {
        return AetherBrigadier.wordArgument(
                raw -> ledger.currencies().find(raw),
                raw -> messages.render("common.unknown-currency", TextTags.of("currency", raw)),
                this::currencyKeys
        );
    }

    int resolve(CommandSender sender, String name, Consumer<UUID> found) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            found.accept(online.getUniqueId());
            return 1;
        }
        return reply(sender, lane.supply(() -> ledger.findPlayerByName(name)), id -> {
            if (id == null) messages.send(sender, "common.unknown-player", TextTags.of("player", name));
            else found.accept(id);
        });
    }

    int transfer(CommandSender sender, Supplier<TransferResult> submit, Consumer<TransferResult> report) {
        return reply(sender, ledger.submit(submit), report);
    }

    <T> int reply(CommandSender sender, CompletableFuture<T> stage, Consumer<T> report) {
        stage.whenCompleteAsync((value, error) -> {
            if (error == null) {
                report.accept(value);
            } else {
                plugin.getSLF4JLogger().error("Economy command failed", error);
                messages.send(sender, "common.unconfirmed");
            }
        }, plugin.scheduler().replies(sender));
        return 1;
    }

    @Nullable Long parseNonNegativeMinor(CommandSender sender, String raw, CurrencySpec spec, boolean allowZero) {
        try {
            long value = MoneyMath128.parseMinor(raw, spec.scale());
            if (value < 0 || (!allowZero && value == 0L)) {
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
