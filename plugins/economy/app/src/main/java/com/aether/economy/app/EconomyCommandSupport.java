package com.aether.economy.app;

import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyLedgerService;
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

/**
 * Shared command parsing and resolution utilities used unidirectionally by
 * {@link EconomyPlayerCommands} and {@link EconomyAdminCommands}.
 */
record EconomyCommandSupport(
        AetherEconomyPlugin plugin,
        EconomyLedgerService ledger,
        EconomyReportService reports,
        MessageCatalog messages
) {
    CustomArgumentType<CurrencySpec, String> currencyArgument() {
        return AetherBrigadier.wordArgument(
                raw -> ledger.currencies().find(raw),
                raw -> messages.render("common.unknown-currency", TextTags.of("currency", raw)),
                this::currencyKeys
        );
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
