package com.aether.economy.app;

import com.aether.gameplay.economy.CurrencyId;
import com.aether.core.config.YamlLoader;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.text.TextTags;
import net.kyori.adventure.translation.GlobalTranslator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class EconomyMessagesTest {
    @Test
    void receiptUsesRecipientLocaleAndTreatsSenderNameAsLiteral(@TempDir Path dir) {
        try (var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            var messages = new MessageBundle("economy", dir, path -> getClass().getResourceAsStream("/" + path), scope);
            var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/config.yml")));
            var coins = config.currencies().require(CurrencyId.COINS).displayName();
            assertEquals("金币", MessageBundle.plain(null, coins));
            var balance = messages.render("money.balance", TextTags.of("target", "Alice", "currency", coins, "balance", "2"));
            assertEquals("[AetherEconomy] Alice has 2 Coins", SafeMiniMessage.plainText(GlobalTranslator.render(balance, Locale.UK)));
            var custom = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.parseString("""
                    currencies:
                      coins: {vault-primary: true, display-name: '<red>Tokens'}
                      gems: {symbol: '*'}
                    """));
            assertEquals("<red>Tokens", MessageBundle.plain(null, custom.currencies().primaryVault().displayName()));
            assertEquals("gems", MessageBundle.plain(null, custom.currencies().require(CurrencyId.of("gems")).displayName()));
            var receipt = messages.render("pay.received", TextTags.of("sender", "<red>Alice", "amount", "10"));
            assertEquals("[AetherEconomy] Received 10 from <red>Alice",
                    SafeMiniMessage.plainText(GlobalTranslator.render(receipt, Locale.US)));
            assertEquals("[AetherEconomy] 收到来自 <red>Alice 的转账 10",
                    SafeMiniMessage.plainText(GlobalTranslator.render(receipt, Locale.CHINA)));
        }
    }
}
