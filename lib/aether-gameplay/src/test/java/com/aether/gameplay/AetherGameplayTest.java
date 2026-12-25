package com.aether.gameplay;

import com.aether.core.arch.BytecodeArchGuard;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherGameplayTest {

    @Test
    void gameplayModuleHasZeroNmsNettySqlOrPacketEventsDependencies() {
        BytecodeArchGuard guard = BytecodeArchGuard.scanMainClassesOf(MoneyMath128.class);
        assertTrue(guard.classCount() >= 10);
        guard.assertNoPackageCycles("com.aether.gameplay");
        guard.assertAllPackagesNullMarked();
        guard.assertNoMutableStaticFields();
        guard.assertNoPublicListener();
        guard.assertPublicApiNeverExposes(List.of(
                "net.milkbowl.vault.",
                "me.clip.placeholderapi.",
                "net.luckperms.api.",
                "de.bluecolored.bluemap.",
                "com.flowpowered.",
                "net.momirealms.craftengine.",
                "net.skinsrestorer.",
                "it.unimi.dsi.fastutil.",
                "com.github.benmanes.caffeine."
        ));
        guard.assertNoDependencyOn(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "ca.spottedleaf.concurrentutil.",
                "com.aether.engine.internal.",
                "com.aether.engine.ui.view.internal.",
                "io.netty.",
                "java.sql.",
                "com.zaxxer.hikari.",
                "org.snakeyaml.",
                "com.github.retrooper.packetevents.",
                "io.github.retrooper.packetevents.",
                "net.momirealms.sparrow."
        ));
        guard.assertNoDependencyOn("com.aether.gameplay.command", List.of(
                "com.aether.gameplay.common.",
                "com.aether.gameplay.integration.",
                "com.aether.gameplay.permission.",
                "com.aether.gameplay.map.",
                "com.aether.gameplay.economy.",
                "com.aether.gameplay.protection.",
                "com.aether.gameplay.managedblock.",
                "com.aether.gameplay.player."
        ));
        guard.assertNoDependencyOn("com.aether.gameplay.common", List.of(
                "com.aether.gameplay.command.",
                "com.aether.gameplay.integration.",
                "com.aether.gameplay.permission.",
                "com.aether.gameplay.map.",
                "com.aether.gameplay.economy.",
                "com.aether.gameplay.protection.",
                "com.aether.gameplay.managedblock.",
                "com.aether.gameplay.player."
        ));
        guard.assertNoDependencyOn("com.aether.gameplay.integration", List.of(
                "com.aether.gameplay.command.",
                "com.aether.gameplay.common.",
                "com.aether.gameplay.permission.",
                "com.aether.gameplay.map.",
                "com.aether.gameplay.economy.",
                "com.aether.gameplay.protection.",
                "com.aether.gameplay.managedblock.",
                "com.aether.gameplay.player."
        ));
        guard.assertNoDependencyOn("com.aether.gameplay.economy", List.of(
                "com.aether.gameplay.command.",
                "com.aether.gameplay.common.",
                "com.aether.gameplay.permission.",
                "com.aether.gameplay.map.",
                "com.aether.gameplay.protection.",
                "com.aether.gameplay.managedblock.",
                "com.aether.gameplay.player."
        ));
        guard.assertNoDependencyOn("com.aether.gameplay.permission", List.of(
                "com.aether.gameplay.command.",
                "com.aether.gameplay.common.",
                "com.aether.gameplay.economy.",
                "com.aether.gameplay.map.",
                "com.aether.gameplay.protection.",
                "com.aether.gameplay.managedblock.",
                "com.aether.gameplay.player."
        ));
        guard.assertNoDependencyOn("com.aether.gameplay.map", List.of(
                "com.aether.gameplay.command.",
                "com.aether.gameplay.common.",
                "com.aether.gameplay.economy.",
                "com.aether.gameplay.permission.",
                "com.aether.gameplay.protection.",
                "com.aether.gameplay.managedblock.",
                "com.aether.gameplay.player."
        ));
        guard.assertNoDependencyOn("com.aether.gameplay.protection", List.of(
                "com.aether.gameplay.integration.",
                "com.aether.gameplay.managedblock.",
                "com.aether.gameplay.economy.",
                "com.aether.gameplay.permission.",
                "com.aether.gameplay.map.",
                "com.aether.gameplay.player."
        ));
        guard.assertNoDependencyOn("com.aether.gameplay.managedblock", List.of(
                "com.aether.gameplay.integration.",
                "com.aether.gameplay.protection.",
                "com.aether.gameplay.economy.",
                "com.aether.gameplay.permission.",
                "com.aether.gameplay.map.",
                "com.aether.gameplay.player."
        ));
        guard.assertNoDependencyOn("com.aether.gameplay.player", List.of(
                "com.aether.gameplay.integration.",
                "com.aether.gameplay.protection.",
                "com.aether.gameplay.managedblock.",
                "com.aether.gameplay.economy.",
                "com.aether.gameplay.permission.",
                "com.aether.gameplay.map."
        ));
        guard.assertNoMethodCall("org.bukkit.inventory.ItemStack", "getItemMeta");
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.Server", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.Server", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.World", "getNearbyEntities");
        guard.assertNoMethodCall("org.bukkit.Material", "isAir");
    }

    @Test
    void moneyMath128HandlesLargeProductsRoundingParsingAndFormatting() {
        long big = 90_000_000_000_000L;
        long tax = MoneyMath128.multiplyPpm(big, 10_000L, MoneyMath128.Rounding.HALF_UP);
        assertEquals(900_000_000_000L, tax);

        assertEquals("123.45", MoneyMath128.formatMinor(12345L, 2));
        assertEquals("-0.05", MoneyMath128.formatMinor(-5L, 2));
        assertEquals("42", MoneyMath128.formatMinor(42L, 0));

        assertEquals(150_000L, MoneyMath128.parseMinor("1.5k", 2));
        assertEquals(1_500L, MoneyMath128.parseMinor("1.5k", 0));
        assertEquals(123_400L, MoneyMath128.parseMinor("1.234k", 2));
        assertEquals(250L, MoneyMath128.parseMinor("2.5", 2));
        long[] split = MoneyMath128.splitProportional(100L, new long[]{1L, 1L, 1L});
        assertEquals(33L, split[0]);
        assertEquals(33L, split[1]);
        assertEquals(34L, split[2]);
        assertEquals(0L, MoneyMath128.splitProportional(0L, new long[]{1L, 2L})[0]);
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.splitProportional(10L, new long[]{0L, 0L}));
        assertEquals(0L, MoneyMath128.fromDouble(0.49999999999999994D, 0, MoneyMath128.Rounding.HALF_UP));
        assertThrows(ArithmeticException.class, () -> MoneyMath128.fromDouble((double) Long.MAX_VALUE, 0, MoneyMath128.Rounding.FLOOR));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.parseMinor("-10", 2));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.parseMinor("1.-5", 2));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.parseMinor(".", 2));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.parseMinor("1.234", 2));
        assertThrows(IllegalArgumentException.class, () -> CurrencyId.of("bad key!"));
    }

    @Test
    void currencyRegistryAndTransferFactoriesEnforceInvariants() {
        CurrencySpec coins = new CurrencySpec(
                CurrencyId.COINS, "Coins", "$", 2,
                new CurrencySpec.Rules(1000L, 1_000_000_000L, true, true, 10_000, true)
        );
        CurrencySpec gems = new CurrencySpec(
                CurrencyId.of("gems"), "Gems", "*", 0,
                new CurrencySpec.Rules(0L, 1_000_000L, false, false, 0, false)
        );
        CurrencyRegistry reg = new CurrencyRegistry(List.of(coins, gems));
        assertEquals(coins, reg.primaryVault());
        assertEquals("$12.34", coins.format(1234L));

        UUID sender = UUID.randomUUID();
        UUID receiver = UUID.randomUUID();
        LedgerTransfer tx = LedgerTransfer.pay(UUID.randomUUID(), "Test", sender, receiver, coins, 1000L, 50L, "pay");
        assertEquals(3, tx.legs().size());
        assertEquals(AccountId.player(sender), tx.legs().get(0).account());
        assertEquals(-1000L, tx.legs().get(0).deltaMinor());
        assertEquals(950L, tx.legs().get(1).deltaMinor());
        assertEquals(50L, tx.legs().get(2).deltaMinor());
    }

    @Test
    void brigadierContextualAndAsyncSuggestionsFilterByInvokingSender() throws Exception {
        CommandSender alice = stubSender("Alice");
        CommandSender bob = stubSender("Bob");
        CommandContext<CommandSourceStack> aliceCtx = stubCommandContext(alice);
        CommandContext<CommandSourceStack> bobCtx = stubCommandContext(bob);

        var syncProvider = AetherBrigadier.suggestStrings(ctx ->
                "Alice".equals(ctx.getSource().getSender().getName())
                        ? List.of("allay", "armadillo", "fox")
                        : List.of("wolf", "warden"));
        var aliceSug = syncProvider.getSuggestions(aliceCtx, new SuggestionsBuilder("a", 0)).get();
        assertEquals(List.of("allay", "armadillo"), aliceSug.getList().stream().map(s -> s.getText()).toList());
        var bobSug = syncProvider.getSuggestions(bobCtx, new SuggestionsBuilder("w", 0)).get();
        assertEquals(List.of("warden", "wolf"), bobSug.getList().stream().map(s -> s.getText()).toList());

        var asyncProvider = AetherBrigadier.suggestStringsAsync(ctx -> CompletableFuture.completedFuture(
                List.of("mini_me", "floating_crystal")));
        var asyncSug = asyncProvider.getSuggestions(aliceCtx, new SuggestionsBuilder("mi", 0)).get();
        assertEquals(List.of("mini_me"), asyncSug.getList().stream().map(s -> s.getText()).toList());

        var arg = AetherBrigadier.wordArgument(
                raw -> raw.startsWith("pet_") ? raw : null,
                raw -> Component.text("Unknown " + raw),
                ctx -> List.of("pet_fox", "pet_cat")
        );
        var argSug = arg.listSuggestions(aliceCtx, new SuggestionsBuilder("pet_f", 0)).get();
        assertEquals(List.of("pet_fox"), argSug.getList().stream().map(s -> s.getText()).toList());
    }

    private static CommandSender stubSender(String name) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static CommandContext<CommandSourceStack> stubCommandContext(CommandSender sender) {
        CommandSourceStack stack = (CommandSourceStack) Proxy.newProxyInstance(
                CommandSourceStack.class.getClassLoader(),
                new Class<?>[]{CommandSourceStack.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getSender" -> sender;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return new CommandContext<>(stack, "", java.util.Map.of(), null, null, List.of(), null, null, null, false);
    }
}
