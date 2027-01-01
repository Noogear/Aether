package com.aether.shop.app;

/** 可预期的资源竞争或窗口失效，交易开始前要求重新确认。 */
final class StaleOffer extends IllegalStateException {
    StaleOffer(String key) { super("Offer unavailable or changed: " + key); }
}
