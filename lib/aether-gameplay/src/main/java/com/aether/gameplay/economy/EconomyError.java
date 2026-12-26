package com.aether.gameplay.economy;

import net.kyori.adventure.text.Component;

/** Deterministic rejection reason returned by {@link TransferResult.Rejected}. */
public enum EconomyError {
    INSUFFICIENT_FUNDS,
    BALANCE_CAP_EXCEEDED,
    UNKNOWN_CURRENCY,
    INVALID_AMOUNT,
    PAY_BLOCKED,
    IDEMPOTENCY_CONFLICT,
    STORAGE_BUSY,
    ROUTING_REJECTED;

    public Component message() {
        return Component.translatable("aether.host.economy.errors." + name());
    }
}
