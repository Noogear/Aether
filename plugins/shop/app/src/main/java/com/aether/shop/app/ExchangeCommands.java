package com.aether.shop.app;

import com.aether.engine.text.MessageBundle;
import com.aether.shop.api.ShopAccess;
import com.aether.shop.api.ShopEscrow.Account;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import org.bukkit.entity.Player;

import java.util.UUID;

record ExchangeCommands(ExchangeDesk desk, Account account) {
    static final int MAX_ORDER_QUANTITY = 1_000_000;

    void register(Commands dispatcher, MessageBundle messages) {
        boolean auction = account == Account.AUCTION;
        var root = Commands.literal(auction ? "ah" : "order")
                .requires(s -> s.getSender() instanceof Player actor && actor.hasPermission(ShopAccess.USE)
                        && desk.available(account))
                .executes(c -> desk.browse(account, actor(c), false))
                .then(Commands.literal("mine").executes(c -> desk.browse(account, actor(c), true)))
                .then(action("cancel", ExchangeAction.CANCEL))
                .then(action("revoke", ExchangeAction.REVOKE).requires(s -> s.getSender().hasPermission(ShopAccess.ADMIN)));
        var price = Commands.argument("minor", LongArgumentType.longArg(1));
        if (auction) {
            root.then(action("buy", ExchangeAction.BUY)).then(action("bid", ExchangeAction.BID));
            price.executes(c -> create(c, 0, 1)).then(Commands.argument("buyout", LongArgumentType.longArg(1))
                    .executes(c -> create(c, LongArgumentType.getLong(c, "buyout"), 1)));
        } else {
            root.then(action("fill", ExchangeAction.FILL));
            price.then(Commands.argument("quantity", IntegerArgumentType.integer(1, MAX_ORDER_QUANTITY))
                    .executes(c -> create(c, 0, IntegerArgumentType.getInteger(c, "quantity"))));
        }
        root.then(Commands.literal(auction ? "sell" : "create")
                .then(Commands.argument("currency", StringArgumentType.word()).then(price)));
        dispatcher.register(root.build(), messages.text(null, auction ? "cmd-ah" : "cmd-order"));
    }

    private int create(CommandContext<CommandSourceStack> c, long buyout, int quantity) {
        return desk.create(account, actor(c), StringArgumentType.getString(c, "currency"),
                LongArgumentType.getLong(c, "minor"), buyout, quantity);
    }

    private LiteralArgumentBuilder<CommandSourceStack> action(String name, ExchangeAction action) {
        var id = Commands.argument("id", ArgumentTypes.uuid());
        if (action == ExchangeAction.BID || action == ExchangeAction.FILL) {
            id.then(Commands.argument("value", LongArgumentType.longArg(1)).executes(c -> desk.request(account, actor(c),
                    action, c.getArgument("id", UUID.class), LongArgumentType.getLong(c, "value"))));
        } else id.executes(c -> desk.request(account, actor(c), action, c.getArgument("id", UUID.class), 0));
        return Commands.literal(name).then(id);
    }

    private static Player actor(CommandContext<CommandSourceStack> c) { return (Player) c.getSource().getSender(); }
}
