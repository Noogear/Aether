package com.aether.shop.api;

import org.bukkit.inventory.ItemStack;

import java.util.Base64;

/** 订单、箱店和交付凭据共用的整组快照，保留原始数量和所有组件。 */
public final class ShopItems {
    private ShopItems() {}

    public static String encode(ItemStack stack) {
        return Base64.getEncoder().encodeToString(stack.serializeAsBytes());
    }

    public static ItemStack decode(String payload) {
        return ItemStack.deserializeBytes(Base64.getDecoder().decode(payload));
    }
}
