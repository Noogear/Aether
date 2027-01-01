package com.aether.shop.api;

import com.aether.core.math.MoneyMath128;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Objects;

/** 玩家实体线程报价事件。调价按注册顺序逐步舍入，确认后不可再次调整。 */
public final class PreTradeEvent extends Event implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();
    private final MarketQuote quote;
    private boolean cancelled;
    private int factor = MoneyMath128.BPS_ONE;

    public PreTradeEvent(MarketQuote quote) {
        this.quote = Objects.requireNonNull(quote, "quote");
    }

    public MarketQuote quote() { return quote; }
    public int factorBps() { return factor; }

    public void multiplyBps(int bps) {
        if (bps <= 0) throw new IllegalArgumentException("Multiplier bps must be positive");
        var rounding = quote.side() == MarketQuote.Side.BUY ? MoneyMath128.Rounding.CEIL : MoneyMath128.Rounding.FLOOR;
        long next = MoneyMath128.multiplyBps(factor, bps, rounding);
        if (next < ShopAccess.MIN_FACTOR_BPS || next > ShopAccess.MAX_FACTOR_BPS) {
            throw new IllegalArgumentException("Multiplier outside 1%..1000%");
        }
        factor = (int) next;
    }

    @Override public boolean isCancelled() { return cancelled; }
    @Override public void setCancelled(boolean value) { cancelled = value; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
