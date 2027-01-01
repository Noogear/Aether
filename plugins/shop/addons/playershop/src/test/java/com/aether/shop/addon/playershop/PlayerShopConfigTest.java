package com.aether.shop.addon.playershop;

import com.aether.core.config.YamlLoader;
import com.aether.gameplay.economy.CurrencyId;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

final class PlayerShopConfigTest {
    @Test void disabledDirectionsAndOneSidedPricesShareTheSameRules() {
        assertTrue(Box.Terms.valid(0, 50));
        assertTrue(Box.Terms.valid(50, 0));
        assertTrue(Box.Terms.valid(50, 50));
        assertFalse(Box.Terms.valid(0, 0));
        assertFalse(Box.Terms.valid(50, 51));
        assertFalse(Box.Terms.valid(-1, 1));
    }

    @Test void eachDirectionRespectsItsOwnPriceSpaceAndQuantityLimit() {
        assertEquals(0, BoxPanel.limit(0, 16, 64));
        assertEquals(0, BoxPanel.limit(40, 0, 64));
        assertEquals(5, BoxPanel.limit(40, 5, 64));
        assertEquals(16, BoxPanel.limit(40, 200, 16));
        assertEquals(1, BoxPanel.limit(Long.MAX_VALUE, 200, 64));
        var terms = new Box.Terms("sample", CurrencyId.COINS, 30, 5, false);
        assertEquals("sold-out", BoxPanel.unavailable(terms, true, 0));
        assertEquals("full", BoxPanel.unavailable(terms, false, 0));
        assertEquals("none-held", BoxPanel.unavailable(terms, false, 7));
    }

    @Test void configCodecLoadsBundledDefaultsAndCachesLimitPolicy() throws IOException {
        String yaml;
        try (var stream = getClass().getResourceAsStream("/config.yml")) {
            assertNotNull(stream);
            yaml = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        var cfg = PlayerShopConfig.CODEC.decodeOrThrow(YamlLoader.parseString(yaml));
        assertEquals(new PlayerShopConfig(0, 16, 32, 48, 24, 36, 30), cfg);
        assertEquals(0L, cfg.tax(1000));
        var taxed = new PlayerShopConfig(25_000, 8, 16, 48, 24, 16, 30);
        assertEquals(25L, taxed.tax(1000));
        assertSame(taxed.playerLimitPolicy(), taxed.playerLimitPolicy());
        assertEquals("aethershop_boxes", taxed.playerLimitPolicy().metaKey());
        assertEquals(8, taxed.playerLimitPolicy().defaultLimit());
    }
}
