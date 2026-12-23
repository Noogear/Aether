package com.aether.gameplay.economy;

/** Deterministic rejection reason returned by {@link TransferResult.Rejected}. */
public enum EconomyError {
    INSUFFICIENT_FUNDS,
    BALANCE_CAP_EXCEEDED,
    UNKNOWN_CURRENCY,
    INVALID_AMOUNT,
    PAY_BLOCKED,
    IDEMPOTENCY_CONFLICT,
    STORAGE_BUSY,
    ROUTING_REJECTED
}
