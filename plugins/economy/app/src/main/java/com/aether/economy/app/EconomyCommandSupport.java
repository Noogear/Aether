package com.aether.economy.app;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.MoneyMath128;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Shared command parsing and resolution utilities used unidirectionally by
 * {@link EconomyPlayerCommands} and {@link EconomyAdminCommands}.
 */
record EconomyCommandSupport(
        AetherEconomyPlugin plugin,
        MemoryBackedLedger ledger,
        EconomyReportService reports,
        MessageBundle messages,
        BackgroundIoExecutor lane,
        SuggestionProvider<CommandSourceStack> onlinePlayers
) {
    CustomArgumentType<CurrencySpec, String> currencyArgument() {
        return AetherBrigadier.wordArgument(
                raw -> ledger.currencies().find(raw),
                raw -> messages.render("common.unknown-currency", TextTags.of("currency", raw)),
                this::currencyKeys
        );
    }

    int resolve(CommandSender sender, String name, Function<UUID, CompletableFuture<@Nullable Component>> operation) {
        Player online = Bukkit.getPlayerExact(name);
        var lookup = online == null ? ledger.lookup(name) : CompletableFuture.completedFuture(online.getUniqueId());
        return reply(sender, lookup.thenCompose(id -> id == null
                ? CompletableFuture.completedFuture(messages.render("common.unknown-player", TextTags.of("player", name)))
                : operation.apply(id)));
    }

    int reply(CommandSender sender, CompletableFuture<@Nullable Component> result) {
        var reply = plugin.scheduler().replyTo(sender);
        result.whenComplete((message, error) -> {
            if (error != null) {
                plugin.getSLF4JLogger().error("Economy command failed", error);
                reply.accept(messages.render("common.unconfirmed"));
            } else if (message != null) {
                reply.accept(message);
            }
        });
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
