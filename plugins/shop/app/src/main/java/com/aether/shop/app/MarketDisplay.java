package com.aether.shop.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSync;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.engine.protocol.ItemPacketOverlayService;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopSounds;
import com.aether.shop.domain.TimeDecayedEma;
import it.unimi.dsi.fastutil.ints.IntList;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static com.aether.core.config.YamlCodec.*;

/** 网络线程只查发布好的展示文本。定价使用实时快照，展示缓存永不参与结算。 */
final class MarketDisplay implements AutoCloseable, ShopSounds {
    record Display(boolean overlay, int refreshSeconds, boolean recipes, boolean smooth) {}
    record Trading(int quoteTtlSeconds, int maxTradeStacks, int lockWaitMs, int maxQuoteRetries,
                   boolean adminCreative, int searchMaxLength) {}
    record Orders(int cap, long duration, int expirePollSeconds, int retryBackoffMinutes, IntList bidQuickStepsBps) {}
    record Options(Display display, Trading trading, Orders orders) {}

    private static final IntList DEFAULT_BID_STEPS = IntList.of(1000, 5000);
    private static final YamlCodec<IntList> BID_STEPS = listOf(intRange(100, 50_000))
            .validate(list -> list.size() <= 4, "At most 4 bid quick steps")
            .map(list -> IntList.of(list.stream().mapToInt(Integer::intValue).toArray()));
    static final YamlCodec<Options> CODEC = mapping("Expected market options", r -> {
        var display = new Display(r.req("worth-overlay", BOOL),
                r.opt("worth-refresh-seconds", intRange(1, 300), 5),
                r.req("observe-recipes", BOOL), r.req("smooth-online", BOOL));
        var trading = new Trading(r.opt("quote-ttl-seconds", intRange(5, 300), 30),
                r.opt("max-trade-stacks", intRange(1, 36), 36),
                r.opt("lock-wait-ms", intRange(0, 10_000), 1500),
                r.opt("max-quote-retries", intRange(0, 5), 2),
                r.opt("allow-admin-creative", BOOL, true),
                r.opt("search-max-length", intRange(16, 200), 100));
        var orders = new Orders(r.req("order-cap", intRange(1, 1000)),
                r.req("order-seconds", longRange(60, 31_536_000)),
                r.opt("order-expire-poll-seconds", intRange(1, 300), 10),
                r.opt("order-retry-backoff-minutes", intRange(1, 1440), 15),
                r.opt("bid-quick-steps-bps", BID_STEPS, DEFAULT_BID_STEPS));
        r.rejectUnknownKeys();
        return r.hasErrors() ? null : new Options(display, trading, orders);
    });

    static final YamlCodec<Map<Cue, Sound>> SOUNDS = enumKeyMapOf(Cue.class, YamlCodec.record(
            NON_BLANK_STRING.validate(Key::parseable, "Invalid sound key").required("type"),
            floatRange(0, 1).required("volume"), floatRange(0.5f, 2).required("pitch"),
            (type, volume, pitch) -> Objects.requireNonNull(YamlFxCodec.playerSound(type, volume, pitch)))
            .strictRecords());

    private final ConfigHandle<Map<Cue, Sound>> sounds;
    private final ConfigHandle<Options> settings;
    private final ItemPacketOverlayService overlays;
    private final ShopMarket market;
    private final PaperRecipes recipes;
    private final TimeDecayedEma players = new TimeDecayedEma();
    private volatile Map<String, Map<Locale, String>> labels = Map.of();
    private @Nullable Registration price;
    private @Nullable Registration observer;
    private @Nullable Registration refreshTask;

    MarketDisplay(ShopMarket market, PaperRecipes recipes, ComponentContext ctx) {
        this.market = market;
        this.recipes = recipes;
        var plugin = market.plugin;
        overlays = plugin.get(ItemPacketOverlayService.class);
        settings = ConfigHandle.ofCodec("shop-market", plugin.getDataPath().resolve("market.yml"), CODEC)
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .defaultResource(() -> plugin.getResource("market.yml")).afterCommit(this::bind).build();
        sounds = ConfigHandle.ofCodec("shop-sounds", plugin.getDataPath().resolve("sounds.yml"), SOUNDS)
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .defaultResource(() -> plugin.getResource("sounds.yml")).build();
        ctx.registerReloadable(sounds);
        ctx.registerReloadable(settings);
        ctx.scope().own(this);
        bind(settings.get());
    }

    @Override public void play(Player viewer, Cue cue) {
        var sound = sounds.get().get(cue);
        if (sound != null && sound.volume() > 0) {
            market.plugin.scheduler().runOnEntity(viewer, () -> viewer.playSound(sound), null);
        }
    }

    Options options() { return settings.get(); }

    int online() {
        int count = market.sessions.onlineSnapshot().length;
        return options().display().smooth() ? (int) Math.round(players.sample(System.currentTimeMillis(), count)) : count;
    }

    private synchronized void bind(Options next) {
        close();
        if (next.display().overlay()) {
            price = overlays.project((viewer, world, locale, type, amount, plain) -> plain ? label(labels.get(type), locale) : null);
            long periodMs = next.display().refreshSeconds() * 1000L;
            refreshTask = market.plugin.scheduler().runAsyncRepeating(periodMs, periodMs, this::refresh);
        }
        if (next.display().recipes()) observer = overlays.observeRecipes(viewer -> recipes.changed());
    }

    static @Nullable String label(@Nullable Map<Locale, String> values, @Nullable Locale locale) {
        if (values == null) return null;
        if (locale == null) return values.get(Locale.SIMPLIFIED_CHINESE);
        var exact = values.get(locale);
        if (exact != null) return exact;
        return values.get(locale.getLanguage().equals("en") ? Locale.US : Locale.SIMPLIFIED_CHINESE);
    }

    private void refresh() {
        var shop = market.plugin.active();
        if (shop == null) return;
        int count = online();
        if (!settings.get().display().overlay()) return;
        var snapshot = market.catalog.get();
        var next = new HashMap<String, Map<Locale, String>>();
        snapshot.sellByItem().forEach((item, product) -> {
            if (item.indexOf(':') >= 0) return;
            var text = shop.journal().index().reference(snapshot, product, Side.SELL, shop.ledger().currencies(), count);
            if (!text.isEmpty()) next.put(item.toLowerCase(Locale.ROOT), market.messages.translations("worth", text));
        });
        if (snapshot == market.catalog.get()) labels = Map.copyOf(next);
    }

    @Override public synchronized void close() {
        if (price != null) price.close();
        if (observer != null) observer.close();
        if (refreshTask != null) refreshTask.close();
        price = null;
        observer = null;
        refreshTask = null;
        labels = Map.of();
    }
}
