package com.aether.shop.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.gameplay.player.ItemTransferLedger.Ticket;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopItems;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** 玩家按报价令牌确认，管理员按操作号追查或按票据号一次性裁决。 */
record ShopCommands(AetherShopPlugin plugin, ShopMarket market, AdminShopEditor editor, PaperRecipes recipes) {
    private static final long DEFAULT_INITIAL_STOCK = 1024L;

    void register(Commands dispatcher) {
        var quick = new ShopQuickCommands(plugin, market);
        dispatcher.register(Commands.literal("shop").requires(AetherBrigadier.requirePlayerWithPermission(ShopAccess.USE))
                .executes(ctx -> {
                    market.open(player(ctx));
                    return 1;
                })
                .then(Commands.literal("contract").then(Commands.argument("product", StringArgumentType.word())
                        .suggests(AetherBrigadier.suggestStrings(market::products))
                        .executes(c -> run(c, shop -> contract(shop, StringArgumentType.getString(c, "product"))))))
                .then(Commands.literal("inbox").executes(c -> market.views.open(player(c), "inbox", Map.of()) ? 1 : 0))
                .then(Commands.literal("basket").executes(c -> market.basket(player(c), false) ? 1 : 0))
                .then(Commands.literal("worth").executes(c -> run(c, s -> quick.worth(s, player(c)))))
                .then(quote("buy", Side.BUY)).then(quote("sell", Side.SELL))
                .then(Commands.literal("confirm").then(Commands.argument("id", ArgumentTypes.uuid())
                        .executes(c -> run(c, s -> market.confirm(s, player(c), id(c)).thenApply(ShopMarket.Receipt::message)))))
                .then(Commands.literal("mail").executes(c -> mail(c, 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                .executes(c -> mail(c, IntegerArgumentType.getInteger(c, "page")))))
                .then(Commands.literal("claim").then(Commands.argument("id", ArgumentTypes.uuid())
                        .executes(c -> run(c, s -> market.claim(s, player(c), id(c))))))
                .build(), market.messages.text(null, "cmd-shop"));
        dispatcher.register(Commands.literal("sell").requires(AetherBrigadier.requirePlayerWithPermission(ShopAccess.USE))
                .executes(c -> market.basket(player(c), false) ? 1 : 0)
                .then(Commands.literal("all").executes(c -> quick.sellAll(player(c))))
                .then(Commands.literal("hand").executes(c -> quick.sellHand(player(c), 0, false))
                        .then(Commands.literal("max").executes(c -> quick.sellHand(player(c), 1, true)))
                        .then(Commands.argument("quantity", IntegerArgumentType.integer(1))
                                .executes(c -> quick.sellHand(player(c), IntegerArgumentType.getInteger(c, "quantity"), false))))
                .build(), market.messages.text(null, "cmd-sell"));
        dispatcher.register(Commands.literal("worth").requires(AetherBrigadier.requirePlayerWithPermission(ShopAccess.USE))
                .executes(c -> run(c, s -> quick.worth(s, player(c)))).build(), market.messages.text(null, "cmd-worth"));
        admin(dispatcher);
    }

    private LiteralArgumentBuilder<CommandSourceStack> quote(String name, Side side) {
        var product = Commands.argument("product", StringArgumentType.word())
                .suggests(AetherBrigadier.suggestStrings(market::products))
                .executes(c -> preview(c, side, 1))
                .then(Commands.argument("quantity", IntegerArgumentType.integer(1))
                        .executes(c -> preview(c, side, IntegerArgumentType.getInteger(c, "quantity"))));
        if (side == Side.SELL) product.then(Commands.literal("max").executes(c -> {
            market.quote(player(c), StringArgumentType.getString(c, "product"), side, 1, false, true);
            return 1;
        }));
        return Commands.literal(name).then(product);
    }

    private int preview(CommandContext<CommandSourceStack> context, Side side, int amount) {
        if (plugin.active() == null) {
            player(context).sendMessage(market.messages.render("loading"));
            return 0;
        }
        market.quote(player(context), StringArgumentType.getString(context, "product"), side, amount, false, false);
        return 1;
    }

    CompletableFuture<Component> contract(ShopSettlement shop, String key) {
        var catalog = market.catalog.get();
        var product = catalog.products().get(key);
        var policy = product == null ? null : product.policy();
        if (policy == null || policy.contractTarget() == 0) {
            return CompletableFuture.completedFuture(market.messages.render("no-contract"));
        }
        return shop.io().supply(() -> {
            var period = policy.window().at(System.currentTimeMillis());
            if (!policy.selected(period)) return market.messages.render("no-contract");
            var id = policy.contractKey(key, period);
            return shop.journal().pool().readSnapshot(s -> {
                var booked = MarketResources.usage(s, id).count();
                var completed = MarketResources.filled(s, id);
                if (catalog != market.catalog.get() || System.currentTimeMillis() >= period.end()) throw new StaleOffer(key);
                return market.messages.render("contract", key, completed, policy.contractTarget(), booked - completed);
            });
        });
    }

    private void admin(Commands dispatcher) {
        dispatcher.register(Commands.literal("ashop").requires(AetherBrigadier.requirePermission(ShopAccess.ADMIN))
                .then(Commands.literal("emc").executes(c -> run(c, s -> editor.diagnose(s.ledger().currencies()))))
                .then(Commands.literal("price").then(Commands.argument("product", StringArgumentType.word())
                        .suggests(AetherBrigadier.suggestStrings(market::products))
                        .then(price("buy", Side.BUY)).then(price("sell", Side.SELL))))
                .then(addProductCmd()).then(addHandCmd())
                .then(Commands.literal("tax").then(Commands.argument("product", StringArgumentType.word())
                        .suggests(AetherBrigadier.suggestStrings(market::products))
                        .then(Commands.argument("ppm", IntegerArgumentType.integer(0, MoneyMath128.PPM_ONE - 1))
                                .executes(c -> run(c, s -> setTax(s, StringArgumentType.getString(c, "product"),
                                        IntegerArgumentType.getInteger(c, "ppm")))))))
                .then(Commands.literal("remove").then(Commands.argument("product", StringArgumentType.word())
                        .suggests(AetherBrigadier.suggestStrings(market::products))
                        .executes(c -> run(c, s -> removeProduct(s, StringArgumentType.getString(c, "product"))))))
                .then(Commands.literal("audit").executes(c -> audit(c, 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                .executes(c -> audit(c, IntegerArgumentType.getInteger(c, "page")))))
                .then(Commands.literal("inspect").then(Commands.argument("id", ArgumentTypes.uuid())
                        .executes(c -> run(c, s -> s.io().supply(() -> render(ShopAudit.detail(s.journal(), id(c))).build())))))
                .then(Commands.literal("reconcile").then(Commands.argument("id", ArgumentTypes.uuid())
                        .executes(c -> run(c, s -> plugin.get(EscrowJournal.class).reconcile(id(c)).thenApply(done ->
                                market.messages.render(done ? "reconciled" : "no-receipt"))))))
                .then(Commands.literal("refund").then(Commands.argument("id", ArgumentTypes.uuid())
                        .executes(c -> run(c, s -> s.refund(id(c), reviewer(c)).thenApply(r ->
                                market.messages.render(r.phase() == ShopIntent.Phase.ROLLED_BACK ? "refunded" : "refund-denied", r.op()))))))
                .then(Commands.literal("reward").then(Commands.argument("id", ArgumentTypes.uuid())
                        .then(Commands.literal("retry").executes(c -> reward(c, true)))
                        .then(Commands.literal("done").executes(c -> reward(c, false)))))
                .then(Commands.literal("container").then(Commands.argument("id", ArgumentTypes.uuid())
                        .then(Commands.literal("retry").executes(c -> retryContainer(c)))
                        .then(Commands.literal("inserted").executes(c -> container(c, true)))
                        .then(Commands.literal("missing").executes(c -> container(c, false)))))
                .then(Commands.literal("review").then(Commands.argument("id", ArgumentTypes.uuid())
                        .then(Commands.literal("return").executes(c -> review(c, true)))
                        .then(Commands.literal("done").executes(c -> review(c, false)))))
                .then(Commands.literal("reload").executes(c -> run(c, s -> reload())))
                .build(), market.messages.text(null, "cmd-admin"));
    }

    private LiteralArgumentBuilder<CommandSourceStack> addProductCmd() {
        return Commands.literal("add").then(Commands.argument("id", StringArgumentType.word())
                .then(Commands.argument("item", StringArgumentType.word())
                        .then(addPrices((c, coin, buy, sell, stock) -> new AdminShopEditor.NewProduct(
                                StringArgumentType.getString(c, "id"), StringArgumentType.getString(c, "item"),
                                coin, buy, sell, stock)))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> addHandCmd() {
        return Commands.literal("addhand").requires(s -> s.getSender() instanceof Player)
                .then(Commands.argument("id", StringArgumentType.word())
                        .then(addPrices((c, coin, buy, sell, stock) -> {
                            var hand = player(c).getInventory().getItemInMainHand();
                            if (hand.isEmpty()) throw new IllegalArgumentException("Empty hand");
                            return new AdminShopEditor.NewProduct(StringArgumentType.getString(c, "id"),
                                    market.identify(hand), coin, buy, sell, stock);
                        })));
    }

    @FunctionalInterface private interface ProductSpecFactory {
        AdminShopEditor.NewProduct build(CommandContext<CommandSourceStack> c, String coin, long buy, long sell, long stock);
    }

    private RequiredArgumentBuilder<CommandSourceStack, String> addPrices(ProductSpecFactory factory) {
        return Commands.argument("currency", StringArgumentType.word())
                .suggests(AetherBrigadier.suggestStrings(this::currencyCodes))
                .then(Commands.argument("buy", LongArgumentType.longArg(1))
                        .then(Commands.argument("sell", LongArgumentType.longArg(1))
                                .executes(c -> run(c, s -> addProduct(s, factory.build(c, StringArgumentType.getString(c, "currency"),
                                        LongArgumentType.getLong(c, "buy"), LongArgumentType.getLong(c, "sell"), DEFAULT_INITIAL_STOCK))))
                                .then(Commands.argument("stock", LongArgumentType.longArg(0))
                                        .executes(c -> run(c, s -> addProduct(s, factory.build(c, StringArgumentType.getString(c, "currency"),
                                                LongArgumentType.getLong(c, "buy"), LongArgumentType.getLong(c, "sell"),
                                                LongArgumentType.getLong(c, "stock"))))))));
    }

    private List<String> currencyCodes() {
        return plugin.get(EconomyLedgerService.class).currencies()
                .all().stream().map(c -> c.id().code()).toList();
    }

    private LiteralArgumentBuilder<CommandSourceStack> price(String key, Side side) {
        return Commands.literal(key).then(Commands.argument("currency", StringArgumentType.word())
                .suggests(AetherBrigadier.suggestStrings(this::currencyCodes))
                .then(Commands.argument("minor", LongArgumentType.longArg(1)).executes(c -> {
                    var change = new AdminShopEditor.Change(StringArgumentType.getString(c, "product"), side,
                            StringArgumentType.getString(c, "currency"), LongArgumentType.getLong(c, "minor"));
                    return run(c, s -> price(s, change));
                })));
    }

    CompletableFuture<Component> reload() {
        return recipes.reload().thenApply(report -> report instanceof ReloadReport.Success
                ? market.messages.render("reloaded") : reloadFailed(report));
    }

    CompletableFuture<Component> price(ShopSettlement shop, AdminShopEditor.Change change) {
        return editor.edit(change, shop.ledger().currencies()).thenApply(report -> report instanceof ReloadReport.Success
                ? market.messages.render("edited", change.product()) : reloadFailed(report));
    }

    CompletableFuture<Component> addProduct(ShopSettlement shop, AdminShopEditor.NewProduct spec) {
        return editor.add(spec, shop.ledger().currencies()).thenApply(report -> report instanceof ReloadReport.Success
                ? market.messages.render("product-added", spec.id()) : reloadFailed(report));
    }

    CompletableFuture<Component> setTax(ShopSettlement shop, String product, int ppm) {
        return editor.setTax(product, ppm, shop.ledger().currencies()).thenApply(report -> report instanceof ReloadReport.Success
                ? market.messages.render("tax-updated", product, ppm) : reloadFailed(report));
    }

    CompletableFuture<Component> removeProduct(ShopSettlement shop, String product) {
        return editor.remove(product, shop.ledger().currencies()).thenApply(report -> report instanceof ReloadReport.Success
                ? market.messages.render("product-removed", product) : reloadFailed(report));
    }

    private Component reloadFailed(ReloadReport report) {
        plugin.getSLF4JLogger().warn("Shop reload failed {}", report);
        return market.messages.render("reload-failed");
    }

    private TextComponent.Builder render(List<ShopAudit.Line> lines) {
        var text = Component.text();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) text.appendNewline();
            var line = lines.get(i);
            text.append(line.render(market.messages));
        }
        return text;
    }

    private int mail(CommandContext<CommandSourceStack> c, int page) {
        int size = ItemTransferLedger.PAGE_SIZE;
        var viewer = player(c);
        return run(c, s -> s.journal().items().readyForOwner(viewer.getUniqueId(), (page - 1L) * size, size)
                .thenCompose(rows -> plugin.scheduler().supplyOnEntity(viewer, () -> mailPage(rows, size, page))));
    }

    private int audit(CommandContext<CommandSourceStack> c, int page) {
        return run(c, s -> s.io().supply(() -> ShopAudit.report(s, page, plugin.get(EscrowJournal.class).audit()))
                .thenCombine(s.journal().items().page(page), this::auditPage));
    }

    private int retryContainer(CommandContext<CommandSourceStack> c) {
        var actor = reviewer(c);
        var op = id(c);
        return run(c, shop -> plugin.get(ContainerJournal.class).retry(op, actor)
                .thenCompose(plugin::resumeContainer).thenApply(v -> market.messages.render("retry-done")));
    }

    private int container(CommandContext<CommandSourceStack> c, boolean inserted) {
        var actor = reviewer(c);
        var operation = id(c);
        return run(c, shop -> plugin.get(ContainerJournal.class).review(operation, actor, inserted)
                .thenCompose(plugin::resumeContainer).thenApply(v -> market.messages.render(inserted ? "insert-done" : "return-done")));
    }

    private int reward(CommandContext<CommandSourceStack> c, boolean retry) {
        var actor = reviewer(c);
        var reward = id(c);
        return run(c, s -> s.io().supply(() -> market.messages.render(ShopRewards.review(s.journal().pool(), reward, actor, retry)
                ? "reward-done" : "reward-missing")));
    }

    private int review(CommandContext<CommandSourceStack> c, boolean give) {
        var actor = reviewer(c);
        var ticket = id(c);
        return run(c, s -> s.io().supply(() -> s.journal().review(ticket, give, actor))
                .thenCompose(result -> result.applied()
                        ? plugin.get(ContainerJournal.class).refundReviewed(ticket)
                                .thenCompose(v -> plugin.resumeContainer(result.box())).thenApply(v -> market.messages.render("review-done"))
                        : CompletableFuture.completedFuture(market.messages.render("review-missing"))));
    }

    private int run(CommandContext<CommandSourceStack> c, Function<ShopSettlement, CompletableFuture<Component>> action) {
        var sender = c.getSource().getSender();
        var reply = plugin.scheduler().replyTo(sender);
        var shop = plugin.active();
        if (shop == null) {
            reply.accept(market.messages.render("loading"));
            return 0;
        }
        CompletableFuture.completedFuture(shop).thenCompose(action).whenComplete((message, error) -> {
            if (error != null) reply.accept(market.failure(error));
            else reply.accept(message);
        });
        return 1;
    }

    private Component auditPage(List<ShopAudit.Line> report, List<Ticket> rows) {
        var text = render(report);
        if (rows.isEmpty()) text.appendNewline().append(market.messages.render("none-admin"));
        for (var row : rows) {
            text.appendNewline().append(market.messages.render("audit-ticket", row.id(), row.state(), row.owner(),
                    row.scope(), row.slot(), row.actor(), Instant.ofEpochMilli(row.updatedMs()), row.review()));
        }
        return text.build();
    }

    private Component mailPage(DatabasePool.Page<Ticket> slice, int size, int page) {
        var rows = slice.rows();
        if (rows.isEmpty() && page == 1) return market.inbox("none");
        var text = Component.text().append(market.inbox("mail-page", page));
        for (var row : rows) {
            var bundle = ShopItems.decodeBundle(row.payload());
            text.appendNewline().append(market.messages.render("mail-line", bundle.sample().effectiveName(), bundle.quantity())
                    .clickEvent(ClickEvent.runCommand("/shop claim " + row.id())));
        }
        if (page > 1) text.appendNewline().append(mailLink("mail-prev", page - 1));
        if ((long) page * size < slice.total()) text.appendNewline().append(mailLink("mail-next", page + 1));
        return text.build();
    }

    private Component mailLink(String key, int page) {
        return market.messages.render(key).clickEvent(ClickEvent.runCommand("/shop mail " + page));
    }

    private static String reviewer(CommandContext<CommandSourceStack> context) {
        var sender = context.getSource().getSender();
        return sender instanceof Player p ? p.getUniqueId().toString() : sender.getName();
    }

    private static UUID id(CommandContext<CommandSourceStack> context) {
        return context.getArgument("id", UUID.class);
    }

    private static Player player(CommandContext<CommandSourceStack> context) {
        return (Player) context.getSource().getSender();
    }
}
