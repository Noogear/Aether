package com.aether.shop.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.execution.ExecutionContext;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.app.EmcRecipes.*;
import com.aether.shop.app.MarketResources.Stock;
import com.aether.shop.app.MarketResources.Usage;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class EmcRecipesTest {
    private static final String RECIPE = "example:press";
    private static final String INPUT = "minecraft:stone";
    private static final String TOOL = "minecraft:iron_ingot";
    private final CurrencyRegistry registry = new CurrencyRegistry(List.of(currency("coins", true), currency("stardust", false)));

    private static CurrencySpec currency(String code, boolean primary) {
        return new CurrencySpec(CurrencyId.of(code), Component.empty(), "$", primary ? 2 : 0,
                new CurrencySpec.Rules(0, 1000000, primary, true, 0, true));
    }

    private ShopCatalog base() {
        return ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/products.yml")));
    }

    private EmcRecipes capture(Part tool, String rule) {
        var settings = EmcRecipes.CODEC.decodeOrThrow(YamlLoader.parseString("""
                imports: {plate: 'example:press'}
                excluded-atoms: []
                recipe-remainders:
                  'example:press': %s
                """.formatted(rule)));
        var inputs = List.of(List.of(new Part(INPUT, 0, null, 1)), List.of(tool));
        return new EmcRecipes(settings, Map.of(RECIPE, new Captured("minecraft:stone_pressure_plate", 1, inputs)));
    }

    private CompositePoolQuoter.Offer quote(ShopCatalog catalog, Side side) {
        var query = new CompositePoolQuoter.Query(UUID.randomUUID(), UUID.randomUUID(), "plate", side, 1, 100, 1, null);
        var stocks = Map.of("stone", new Stock("stone", 4096, 0, 0, 0, 0), "iron", new Stock("iron", 2048, 0, 0, 0, 0));
        var data = new CompositePoolQuoter.Snapshot(stocks, new Usage("buy", 0, 0), new Usage("sell", 0, 0), null, Long.MAX_VALUE);
        return new CompositePoolQuoter(catalog, registry, query, data).select(ExecutionContext.create());
    }

    @Test void rulesAreRecipeScopedAndDurabilityNeedsExplicitVerification() {
        var tool = new Part(TOOL, 100, null, 1);
        var diagnostics = new ConfigDiagnostics();
        var unsafe = capture(tool, "{}").bind(base(), diagnostics);
        assertTrue(diagnostics.formatReport().contains(RECIPE));
        assertThrows(StaleOffer.class, () -> quote(unsafe, Side.SELL));
        var keep = capture(tool, "{'minecraft:iron_ingot': {action: KEEP, verified: true}}").bind(base(), diagnostics);
        assertEquals(60, quote(keep, Side.SELL).quote().amounts().get(CurrencyId.COINS));
        var damage = capture(tool, "{'minecraft:iron_ingot': {action: DAMAGE, amount: 2, verified: true}}").bind(base(), diagnostics);
        var paid = quote(damage, Side.BUY);
        assertEquals(121, paid.quote().amounts().get(CurrencyId.COINS));
        assertEquals(1, paid.resources().moves().size());
        assertEquals("iron", paid.resources().observations().getFirst().pool());
        assertThrows(IllegalArgumentException.class, () -> capture(tool, "{'minecraft:iron_ingot': {action: KEEP, verified: false}}"));
        assertThrows(IllegalArgumentException.class, () -> capture(tool, "{'minecraft:iron_ingot': {action: DAMAGE, verified: true}}"));
    }

    @Test void defaultRemainderCreditsTheOppositePriceAndAnOverrideReplacesThatRule() {
        var tool = new Part(TOOL, 0, INPUT, 1);
        var defaults = capture(tool, "{}").bind(base(), new ConfigDiagnostics());
        assertEquals(1041, quote(defaults, Side.BUY).quote().amounts().get(CurrencyId.COINS));
        assertEquals(409, quote(defaults, Side.SELL).quote().amounts().get(CurrencyId.COINS));
        var rule = "{'minecraft:iron_ingot': {action: REPLACE, item: 'minecraft:stone', count: 2, verified: true}}";
        var replaced = capture(tool, rule).bind(base(), new ConfigDiagnostics());
        assertEquals(981, quote(replaced, Side.BUY).quote().amounts().get(CurrencyId.COINS));
        assertEquals(309, quote(replaced, Side.SELL).quote().amounts().get(CurrencyId.COINS));
    }

    @Test void limitsRejectUnknownStageAndScaleOnlyFromTheOriginalBase() {
        var limit = new ShopCatalog.Policy(com.aether.shop.domain.RotationWindow.parse("daily", java.time.ZoneOffset.UTC),
                10, 35, null, 0, 0, null, 500);
        assertThrows(StaleOffer.class, () -> limit.maximum(false, null));
        assertEquals(35, limit.maximum(false, 0));
        assertEquals(40, limit.maximum(false, 3));
        assertEquals(11, limit.maximum(true, 2));
    }

    @Test void rotationAndContractBonusUseIdenticalStableWindowTerms() {
        var source = """
                item:
                  item: STONE
                  pool: rock
                  initial-stock: 20
                  funding: ROUTED
                  buy: {coins: 120}
                  sell: {coins: 80}
                  tax-ppm: 0
                  limits:
                    window: {period: daily, zone: UTC}
                    contract-target: 100
                    contract-bonus-bps: 2500
                    rotation: {slot: 0, slots: 2, picks: 1, seed: 44, black-market: true}
                """;
        var product = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(source)).products().get("item");
        var other = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(source.replace("slot: 0", "slot: 1")));
        for (int i = 0; i < 30; i++) {
            long day = i * 86_400_000L;
            assertNotEquals(product.visible(day), other.products().get("item").visible(day));
            assertEquals(product.visible(day), product.visible(day + 86_399_999));
        }
        assertThrows(IllegalArgumentException.class, () -> ShopCatalog.codec(registry)
                .decodeOrThrow(YamlLoader.parseString(source.replace("2500", "5100"))));
        var catalog = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(source.replace("slots: 2", "slots: 1")));
        var query = new CompositePoolQuoter.Query(UUID.randomUUID(), UUID.randomUUID(), "item", Side.SELL, 1, 1, 1, null);
        var limit = new MarketResources.Limit(new Usage("window", 0, 0), null, 100, 0);
        var snap = new CompositePoolQuoter.Snapshot(Map.of("rock", new Stock("rock", 20, 0, 0, 0, 0)),
                new Usage("b", 0, 0), new Usage("s", 0, 0), limit, Long.MAX_VALUE);
        var offer = new CompositePoolQuoter(catalog, registry, query, snap).select(ExecutionContext.create());
        assertEquals(100, offer.quote().amounts().get(CurrencyId.COINS));
    }

    @Test void scanBindsAlternativesInTheFirstPricedLayerAndNeverRepricesAtoms() {
        var settings = new Settings(Map.of(), Map.of(), List.of(), true);
        var plate = "minecraft:stone_pressure_plate";
        var brick = "minecraft:stone_bricks";
        var stoneInput = List.of(List.of(new Part(INPUT, 0, null, 1)));
        var fromPlate = List.of(List.of(new Part(plate, 0, null, 1)));
        var scan = new EmcRecipes(settings, Map.of("vanilla:1", new Captured(plate, 1, stoneInput),
                "vanilla:2", new Captured(plate, 2, stoneInput), "vanilla:3", new Captured(brick, 1, fromPlate),
                "vanilla:4", new Captured(INPUT, 10, fromPlate), "vanilla:5", new Captured("minecraft:dirt", 1,
                        List.of(List.of(new Part("minecraft:dirt", 0, null, 1))))));
        var catalog = scan.bind(base(), new ConfigDiagnostics());
        var plans = catalog.plans().get("emc.minecraft.stone_bricks");
        assertEquals(2, plans.size());
        assertTrue(plans.stream().noneMatch(plan -> plan.safeSell()));
        assertFalse(catalog.keys().contains("emc.minecraft.dirt"));
        assertFalse(catalog.keys().contains("emc.minecraft.stone"));
    }

    @Test void packagedSettingsExcludeAllThreeRawMetalsFromSuggestions() {
        var settings = EmcRecipes.CODEC.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/settings/emc_overrides.yml")));
        assertTrue(settings.imports().isEmpty());
        var slots = List.of("raw_gold", "raw_iron", "raw_copper", "dirt").stream()
                .map(key -> List.of(new Part("minecraft:" + key, 0, null, 1))).toList();
        var scan = new EmcRecipes(settings, Map.of(RECIPE, new Captured("minecraft:stone_pressure_plate", 1, slots)));
        assertEquals("minecraft:dirt", assertDoesNotThrow(() -> scan.missing(base()).getFirst().key()));
        assertEquals(1, scan.missing(base()).size());
    }

    @Test void referenceUsesEachCurrencyAndNewerLowerPricesWin() {
        var index = new WorthIndex();
        var catalog = base();
        var price = index.reference(catalog, "amethyst", Side.SELL, registry, 1);
        assertTrue(price.contains("$2.00 coins"), price);
        assertTrue(price.contains("$1 stardust"), price);
        var low = new WorthIndex.Change(new Stock("iron", 8192, 0, 2, 0, 0), 1, 0);
        var old = new WorthIndex.Change(new Stock("iron", 512, 0, 1, 0, 0), 1, 0);
        index.publish(List.of(old), false, false);
        String first = index.reference(catalog, "iron", Side.BUY, registry, 1);
        index.publish(List.of(low), false, false);
        index.publish(List.of(old), false, false);
        var now = index.reference(catalog, "iron", Side.BUY, registry, 1);
        assertNotEquals(first, now);
        assertEquals("$5.05 coins", now);
    }

    @Test void recipeBindingsOnlyChangeWithCommittedCatalog(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("products.yml");
        java.nio.file.Files.copy(getClass().getResourceAsStream("/products.yml"), file);
        var selected = new java.util.concurrent.atomic.AtomicReference<>(new EmcRecipes(
                new EmcRecipes.Settings(Map.of(), Map.of(), List.of(), false), Map.of()));
        var codec = ShopCatalog.codec(registry);
        var handle = com.aether.core.config.ConfigHandle.<ShopCatalog>builder("shop-products", file, (section, diagnostics) ->
                selected.get().bind(codec.decode(section, diagnostics), diagnostics)).build();
        var prior = handle.get();
        assertFalse(prior.observesRecipes());
        selected.set(capture(new Part(TOOL, 100, null, 1), "{'minecraft:iron_ingot': {action: KEEP, verified: true}}"));
        var prepared = handle.prepareReload();
        assertSame(prior, handle.get());
        prepared.commit();
        assertTrue(handle.get().observesRecipes());
        assertTrue(handle.get().products().containsKey("plate"));
        prepared.rollback();
        assertSame(prior, handle.get());
        java.nio.file.Files.writeString(file, "invalid: {}");
        assertThrows(RuntimeException.class, handle::prepareReload);
        assertSame(prior, handle.get());
    }
}
