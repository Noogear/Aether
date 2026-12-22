package com.aether.gameplay.economy;

import java.util.Objects;
import java.util.UUID;

/** Immutable account identifier supporting player wallets, island treasuries, and system sinks/faucets. */
public record AccountId(Type type, String ownerKey) {

    /** Account category encoded in ledger storage. */
    public enum Type {
        PLAYER(0),
        ISLAND(1),
        SYSTEM(2);

        private final int code;

        Type(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }

        public static Type fromCode(int code) {
            return switch (code) {
                case 0 -> PLAYER;
                case 1 -> ISLAND;
                case 2 -> SYSTEM;
                default -> throw new IllegalArgumentException("Unknown AccountId.Type code: " + code);
            };
        }
    }

    public static final AccountId SYSTEM_FAUCET = system("faucet");
    public static final AccountId SYSTEM_SINK = system("sink");
    public static final AccountId SYSTEM_TAX = system("tax");

    public AccountId {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(ownerKey, "ownerKey");
        if (ownerKey.isBlank()) {
            throw new IllegalArgumentException("ownerKey must not be blank");
        }
    }

    public static AccountId player(UUID playerId) {
        return new AccountId(Type.PLAYER, Objects.requireNonNull(playerId, "playerId").toString());
    }

    public static AccountId island(UUID islandId) {
        return new AccountId(Type.ISLAND, Objects.requireNonNull(islandId, "islandId").toString());
    }

    public static AccountId system(String name) {
        return new AccountId(Type.SYSTEM, Objects.requireNonNull(name, "name"));
    }

    public boolean isSystem() {
        return type == Type.SYSTEM;
    }
}
