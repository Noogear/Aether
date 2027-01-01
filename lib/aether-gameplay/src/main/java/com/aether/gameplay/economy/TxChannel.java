package com.aether.gameplay.economy;

import net.kyori.adventure.text.Component;

/** Canonical economy transaction channel for macro supply/sink reporting and auditing. */
public enum TxChannel {
    ADMIN(1),
    PAY(2),
    SHOP(3),
    AUCTION(4),
    QUEST(5),
    CHEST_SELL(6),
    MINION(7),
    ISLAND_BANK(8),
    VAULT(9),
    SYSTEM(10),
    BLACK_MARKET(11),
    PLAYER_SHOP(12),
    BUY_ORDER(13),
    REFUND(14);

    private static final TxChannel[] VALUES = values();

    private final int code;

    TxChannel(int code) {
        this.code = code;
    }

    public Component message() {
        return Component.translatable("aether.host.economy.channels." + name());
    }

    public int code() {
        return code;
    }

    public static TxChannel fromCode(int code) {
        for (TxChannel ch : VALUES) {
            if (ch.code == code) return ch;
        }
        throw new IllegalArgumentException("Unknown TxChannel code: " + code);
    }
}
