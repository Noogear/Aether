package com.aether.shop.api;

import org.bukkit.inventory.ItemStack;

import java.util.Base64;
import java.util.Objects;

/**
 * 商店体系唯一的物品编码规范：
 * <ul>
 *   <li><b>单件样品（Sample）</b>：恒为 {@code amount == 1} 的 Base64 字节串，用于商品模板、订单与箱店定义。</li>
 *   <li><b>交付批次（Bundle）</b>：恒为 {@code <quantity>:<sampleBase64>}，支持 1 至多组完整件数无损流转。</li>
 * </ul>
 */
public final class ShopItems {
    /** 解码后的规范单件样品（{@code amount == 1}）与精确总件数。 */
    public record Bundle(ItemStack sample, int quantity) {
        public Bundle {
            Objects.requireNonNull(sample, "sample");
            if (sample.isEmpty() || quantity < 1) throw new IllegalArgumentException("Invalid bundle");
            sample = sample.asOne();
        }

        /** 返回受最大堆叠截断的界面预览图标副本。 */
        public ItemStack preview() {
            return sample.asQuantity(Math.min(quantity, sample.getMaxStackSize()));
        }

        public String samplePayload() { return encodeSample(sample); }
        public String encode() { return encodeBundle(sample, quantity); }
    }

    private ShopItems() {}

    /** 将非空物品规范化为单件（{@code amount == 1}）后编码为 Base64。 */
    public static String encodeSample(ItemStack stack) {
        Objects.requireNonNull(stack, "stack");
        if (stack.isEmpty()) throw new IllegalArgumentException("Empty item sample");
        return Base64.getEncoder().encodeToString(stack.asOne().serializeAsBytes());
    }

    /** 严格解码单件样品 Base64，拒绝含批次前缀或数量非 1 的非法载荷。 */
    public static ItemStack decodeSample(String payload) {
        Objects.requireNonNull(payload, "payload");
        if (payload.isEmpty() || payload.indexOf(':') >= 0) throw new IllegalArgumentException("Invalid item sample");
        var stack = ItemStack.deserializeBytes(Base64.getDecoder().decode(payload));
        if (stack.isEmpty() || stack.getAmount() != 1) throw new IllegalArgumentException("Expected single-item sample");
        return stack;
    }

    /** 将物品与精确数量编码为统一批次载荷 {@code <quantity>:<sampleBase64>}。 */
    public static String encodeBundle(ItemStack sample, int quantity) {
        if (quantity < 1) throw new IllegalArgumentException("Invalid bundle quantity");
        return quantity + ":" + encodeSample(sample);
    }

    /** 零反序列化组合单件样品载荷与精确数量为批次载荷 {@code <quantity>:<samplePayload>}。 */
    public static String encodeBundle(String samplePayload, int quantity) {
        Objects.requireNonNull(samplePayload, "samplePayload");
        if (samplePayload.isEmpty() || samplePayload.indexOf(':') >= 0 || quantity < 1) {
            throw new IllegalArgumentException("Invalid bundle payload");
        }
        return quantity + ":" + samplePayload;
    }

    /** 严格解码统一批次载荷 {@code <quantity>:<sampleBase64>}。 */
    public static Bundle decodeBundle(String payload) {
        Objects.requireNonNull(payload, "payload");
        int sep = payload.indexOf(':');
        if (sep <= 0) throw new IllegalArgumentException("Invalid bundle payload");
        int count = Integer.parseInt(payload, 0, sep, 10);
        return new Bundle(decodeSample(payload.substring(sep + 1)), count);
    }
}
