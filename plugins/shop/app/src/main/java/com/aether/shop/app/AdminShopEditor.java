package com.aether.shop.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlEditor;
import com.aether.core.config.YamlLoader;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.shop.api.MarketQuote.Side;
import net.kyori.adventure.text.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;

/** 通过结构化 YAML AST 修改商品目录（保留注释与安全转义），编辑与重载同序并在失败时原子回滚。 */
final class AdminShopEditor {
    record Change(String product, Side side, String currency, long value) {}
    record NewProduct(String id, String item, String currency, long buy, long sell, long initialStock) {}
    private record Revision(byte[] old, byte[] proposed) {}

    private final PaperRecipes recipes;
    private final ShopMarket market;
    private final Path path;
    private final BackgroundIoExecutor disk;

    AdminShopEditor(ShopMarket market, PaperRecipes recipes) {
        this.recipes = recipes;
        this.market = market;
        path = market.catalog.file();
        disk = market.plugin.io(BackgroundIoExecutor.IoDomain.DISK);
    }

    CompletableFuture<ReloadReport> edit(Change change, CurrencyRegistry currencies) {
        return apply(change.product(), text -> replace(text, change, currencies));
    }

    CompletableFuture<ReloadReport> add(NewProduct spec, CurrencyRegistry currencies) {
        return apply(spec.id(), text -> addProduct(text, spec, currencies));
    }

    CompletableFuture<ReloadReport> setTax(String product, int taxPpm, CurrencyRegistry currencies) {
        return apply(product, text -> updateTax(text, product, taxPpm, currencies));
    }

    CompletableFuture<ReloadReport> remove(String product, CurrencyRegistry currencies) {
        return apply(product, text -> removeProduct(text, product, currencies));
    }

    private CompletableFuture<ReloadReport> apply(String key, UnaryOperator<String> transform) {
        var catalog = market.catalog.get();
        return recipes.serializeReload(() -> disk.supply(() -> {
            if (market.catalog.get() != catalog) throw new StaleOffer(key);
            var old = read(path);
            var proposed = transform.apply(new String(old, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
            if (!Arrays.equals(old, read(path))) throw new StaleOffer(path.toString());
            AtomicFiles.writeAtomicUnchecked(path, proposed);
            return new Revision(old, proposed);
        }).thenCompose(revision -> market.plugin.reloadComponentsAsync().whenCompleteAsync((report, failure) -> {
            if (failure == null && report instanceof ReloadReport.Success) return;
            if (!Arrays.equals(revision.proposed(), read(path))) throw new StaleOffer(path.toString());
            AtomicFiles.writeAtomicUnchecked(path, revision.old());
        }, disk)));
    }

    CompletableFuture<Component> diagnose(CurrencyRegistry currencies) {
        return recipes.scan().thenApplyAsync(snapshot -> {
            var base = ShopCatalog.codec(currencies).decodeOrThrow(YamlLoader.loadFile(path));
            var missing = snapshot.missing(base);
            if (!missing.isEmpty()) return market.messages.render("emc-missing", missing.stream().limit(20).toList());
            var diagnostics = new ConfigDiagnostics();
            var catalog = snapshot.bind(base, diagnostics);
            if (!diagnostics.entries().isEmpty()) market.plugin.getSLF4JLogger().info("EMC {}", diagnostics.formatReport());
            return market.messages.render("emc-check", snapshot.recipes().size(), catalog.keys().size(),
                    diagnostics.errorCount(), diagnostics.warningCount());
        }, disk);
    }

    static String replace(String original, Change change, CurrencyRegistry registry) {
        var editor = YamlEditor.parse(original);
        if (!editor.isMapping(change.product())) throw new IllegalArgumentException("Unknown product");
        String side = change.side().name().toLowerCase(Locale.ROOT);
        if (!editor.isMapping(change.product(), side)) throw new IllegalArgumentException("Unknown price");
        String text = editor.set(change.value(), change.product(), side, change.currency()).render();
        var updated = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(text));
        var source = updated.products().get(change.product()).source();
        if (source == null || (change.side() == Side.BUY ? source.buy() : source.sell()).get(change.currency()) != change.value()) {
            throw new IllegalArgumentException("Edit did not resolve to the specified price");
        }
        return text;
    }

    static String updateTax(String original, String productKey, int taxPpm, CurrencyRegistry registry) {
        if (taxPpm < 0 || taxPpm >= MoneyMath128.PPM_ONE) throw new IllegalArgumentException("Invalid tax");
        var editor = YamlEditor.parse(original);
        if (!editor.isMapping(productKey)) throw new IllegalArgumentException("Unknown product");
        String text = editor.set(taxPpm, productKey, "tax-ppm").render();
        var updated = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(text));
        if (updated.products().get(productKey).taxPpm() != taxPpm) throw new IllegalArgumentException("Tax edit failed");
        return text;
    }

    static String addProduct(String original, NewProduct spec, CurrencyRegistry registry) {
        var editor = YamlEditor.parse(original);
        if (editor.contains(spec.id())) throw new IllegalArgumentException("Duplicate product");
        var fields = new LinkedHashMap<String, Object>();
        fields.put("item", spec.item());
        fields.put("pool", spec.id());
        fields.put("initial-stock", spec.initialStock());
        fields.put("funding", "ROUTED");
        fields.put("tax-ppm", 0);
        String text = editor.putMapping(fields, false, spec.id())
                .putMapping(Map.of(spec.currency(), spec.buy()), true, spec.id(), "buy")
                .putMapping(Map.of(spec.currency(), spec.sell()), true, spec.id(), "sell")
                .render();
        var updated = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(text));
        if (!updated.products().containsKey(spec.id())) throw new IllegalArgumentException("Product add failed");
        return text;
    }

    static String removeProduct(String original, String productKey, CurrencyRegistry registry) {
        var editor = YamlEditor.parse(original);
        if (!editor.remove(productKey)) throw new IllegalArgumentException("Unknown product");
        String text = editor.render();
        var updated = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(text));
        if (updated.products().containsKey(productKey)) throw new IllegalArgumentException("Product remove failed");
        return text;
    }

    private static byte[] read(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
