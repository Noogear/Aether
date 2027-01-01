package com.aether.shop.app;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.economy.app.EconomyFixture;
import com.aether.gameplay.economy.*;
import com.aether.shop.api.MarketQuote;
import com.aether.shop.api.MarketQuote.FundingMode;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.app.ShopIntent.Order;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
abstract class ShopFixture {
    @TempDir Path dir;
    final UUID player = UUID.randomUUID();
    final CurrencyId coin = CurrencyId.COINS;
    final CurrencyId dust = CurrencyId.of("stardust");
    final AccountId wallet = AccountId.player(player);
    ResourceScope scope;
    ShopSettlement shop;
    ShopJournal journal;
    EconomyLedgerService ledger;

    @BeforeEach void open() {
        scope = new ResourceScope(e -> { throw new AssertionError(e); });
        var io = scope.own(new BackgroundIoExecutor("recovery", 1));
        var db = scope.own(new DatabasePool(DatabaseConfig.sqlite(dir.resolve("shop.db"), "shop"), io));
        var economy = scope.own(new DatabasePool(DatabaseConfig.sqlite(dir.resolve("economy.db"), "ledger"), io));
        var currencies = new CurrencyRegistry(List.of(spec(coin, true), spec(dust, false)));
        ledger = EconomyFixture.open(scope, economy, io, currencies);
        journal = new ShopJournal(db, new ShopDatabase(db).migrate(), new WorthIndex());
        shop = new ShopSettlement(journal, ledger, io, new ResourceReservationManager(() -> 1500));
    }

    static CurrencySpec spec(CurrencyId coin, boolean primary) {
        return new CurrencySpec(coin, Component.empty(), "$", primary ? 2 : 0,
                new CurrencySpec.Rules(1000, 100000, primary, true, 0, true));
    }

    @AfterEach void close() {
        scope.close();
    }

    MarketResources allocation(String pool, long initial) {
        var stock = journal.pool().read(s -> MarketResources.read(s, pool, initial));
        return new MarketResources(List.of(new MarketResources.Move(stock, 1, 0, 0)), List.of(), List.of(), Long.MAX_VALUE);
    }

    Order order(Side side) {
        var quote = new MarketQuote(UUID.randomUUID(), player, "stone", side, 1, FundingMode.ROUTED,
                Map.of(coin, 120L), UUID.randomUUID(), "direct");
        return new Order(quote, null, allocation("pool", 1), "snapshot", null, List.of(), TxChannel.SHOP);
    }

    void restart() {
        close();
        open();
        shop.recover((id, error) -> { throw new AssertionError(id.toString(), error); }).join();
    }

}
