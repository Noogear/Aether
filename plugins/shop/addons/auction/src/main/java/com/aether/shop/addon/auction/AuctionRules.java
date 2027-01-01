package com.aether.shop.addon.auction;

import com.aether.core.config.YamlCodec;
import com.aether.core.math.MoneyMath128;
import com.aether.shop.api.TradeBoard;

import java.util.Objects;
import java.util.function.Supplier;

import static com.aether.core.config.YamlCodec.intRange;
import static com.aether.core.config.YamlCodec.longRange;

/** 跨入一口价的报价直接按一口价执行，最低加价、防狙击时长与上架手续费均由配置驱动。 */
final class AuctionRules implements TradeBoard.Auction {
    record Config(int minIncrementBps, long minIncrementMinor, long antiSnipeSeconds,
                  int listingFeePpm, long minListingFeeMinor) {}

    static final YamlCodec<Config> CODEC = YamlCodec.record(
            intRange(0, 5_000).required("min-increment-bps"),
            longRange(1, Long.MAX_VALUE).required("min-increment-minor"),
            longRange(0, 600).required("anti-snipe-seconds"),
            intRange(0, 500_000).required("listing-fee-ppm"),
            longRange(0, Long.MAX_VALUE).required("min-listing-fee-minor"),
            Config::new).strictRecords();

    private final Supplier<Config> config;

    AuctionRules(Supplier<Config> config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    @Override public void validate(Terms terms) {
        if (terms.buyout() != 0 && terms.buyout() < terms.price()) throw new IllegalArgumentException("Buyout below minimum");
    }

    @Override public long minimumBid(Listing listing) {
        return minimumBid(listing, config.get());
    }

    private static long minimumBid(Listing listing, Config cfg) {
        var pos = listing.position();
        var terms = listing.terms();
        if (pos.bidder() == null || pos.reserved() == 0) return terms.price();
        long current = pos.reserved();
        long pct = cfg.minIncrementBps() == 0 ? 0L
                : MoneyMath128.multiplyBps(current, cfg.minIncrementBps(), MoneyMath128.Rounding.CEIL);
        long inc = Math.max(cfg.minIncrementMinor(), pct);
        long next = current > Long.MAX_VALUE - inc ? Long.MAX_VALUE : current + inc;
        if (terms.buyout() > 0 && next > terms.buyout()) next = terms.buyout();
        return Math.max(terms.price(), next);
    }

    @Override public long listingFee(Terms terms) {
        var cfg = config.get();
        long pct = cfg.listingFeePpm() == 0 ? 0L
                : MoneyMath128.multiplyPpm(terms.price(), cfg.listingFeePpm(), MoneyMath128.Rounding.CEIL);
        return Math.max(cfg.minListingFeeMinor(), pct);
    }

    @Override public long antiSnipeSeconds() {
        return config.get().antiSnipeSeconds();
    }

    @Override public Bid bid(Listing listing, long proposed, long now) {
        var position = listing.position();
        var terms = listing.terms();
        var cfg = config.get();
        if (now >= position.expires() || proposed < minimumBid(listing, cfg)) {
            throw new IllegalArgumentException("Stale bid");
        }
        if (terms.buyout() != 0 && proposed >= terms.buyout()) return new Bid(terms.buyout(), true, position.expires());
        long snipeMs = cfg.antiSnipeSeconds() * 1000L;
        long nextExpires = snipeMs == 0 ? position.expires() : Math.max(position.expires(), Math.addExact(now, snipeMs));
        return new Bid(proposed, false, nextExpires);
    }
}
