package com.aether.shop.app;

import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlNode;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.shop.api.MarketQuote.Side;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/** 只替换管理员指定的一个单价，保留注释、插值及原始排版。编辑与手工重载同序。 */
final class AdminShopEditor {
    record Change(String product, Side side, String currency, long value) {}
    private record Revision(byte[] old, byte[] proposed) {}
    private static final Pattern NUMBER = Pattern.compile("(?:\"[^\"]+\"|'[^']+'|[^\\s:,{}]+)\\s*:\\s*([0-9]+)(?=[,}\\s#]|$)");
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
        var catalog = market.catalog.get();
        return recipes.ordered(() -> disk.supply(() -> {
            if (market.catalog.get() != catalog) throw new StaleOffer(change.product());
            var old = read(path);
            var proposed = replace(new String(old, StandardCharsets.UTF_8), change, currencies).getBytes(StandardCharsets.UTF_8);
            if (!Arrays.equals(old, read(path))) throw new StaleOffer(path.toString());
            AtomicFiles.writeAtomicUnchecked(path, proposed);
            return new Revision(old, proposed);
        }).thenCompose(revision -> market.plugin.reloadComponentsAsync().whenCompleteAsync((report, failure) -> {
                    if (failure == null && report instanceof ReloadReport.Success) return;
                    if (!Arrays.equals(revision.proposed(), read(path))) throw new StaleOffer(path.toString());
                    AtomicFiles.writeAtomicUnchecked(path, revision.old());
                }, disk)));
    }

    CompletableFuture<net.kyori.adventure.text.Component> diagnose(CurrencyRegistry currencies) {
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
        var root = YamlLoader.parseString(original);
        var product = root.asNode().child(change.product());
        if (!(product instanceof YamlNode.Mapping section)) throw new IllegalArgumentException("Unknown product");
        String side = change.side().name().toLowerCase(Locale.ROOT);
        var prices = section.child(side);
        if (!(prices instanceof YamlNode.Mapping values) || values.child(change.currency()) == null) {
            throw new IllegalArgumentException("Unknown price");
        }
        var mark = values.spanOf(change.currency());
        int offset = 0;
        for (int i = 1; i < mark.line(); i++) offset = original.indexOf('\n', offset) + 1;
        int start = original.offsetByCodePoints(offset, mark.column() - 1);
        var matcher = NUMBER.matcher(original).region(start, original.length());
        if (!matcher.lookingAt()) throw new IllegalArgumentException("Expected an editable integer price");
        var text = original.substring(0, matcher.start(1)) + change.value() + original.substring(matcher.end(1));
        var updated = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(text));
        var source = updated.products().get(change.product()).source();
        if (source == null || (change.side() == Side.BUY ? source.buy() : source.sell()).get(change.currency()) != change.value()) {
            throw new IllegalArgumentException("Edit did not resolve to the specified price");
        }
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
