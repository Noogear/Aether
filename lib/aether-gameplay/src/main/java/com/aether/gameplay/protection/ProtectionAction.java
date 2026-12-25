package com.aether.gameplay.protection;

/** Canonical gameplay action categories evaluated by {@link ProtectionService}. */
public enum ProtectionAction {
    PLACE,
    BREAK,
    OPEN_CONTAINER,
    INTERACT,
    CUSTOM_BLOCK_PLACE,
    CUSTOM_BLOCK_BREAK,
    CUSTOM_BLOCK_INTERACT,
    FURNITURE_PLACE,
    FURNITURE_BREAK,
    FURNITURE_INTERACT,
    CREATE_SHOP,
    TRADE_SHOP,
    DAMAGE_ENTITY,
    DAMAGE_PLAYER
}
