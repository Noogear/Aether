package com.aether.shop.app;

import com.aether.core.config.YamlSync;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.engine.protocol.ItemPacketOverlayService;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.api.ShopSounds;
import com.aether.shop.domain.PoolMetricsRing;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import static com.aether.core.config.YamlCodec.*;

/** 网络线程只查发布好的展示文本。定价使用实时快照，展示缓存永不参与结算。 */
final class MarketDisplay implements AutoCloseable, ShopSounds {
    record Options(boolean overlay, boolean recipes, boolean smooth, int cap, long duration) {}
    private static final YamlCodec<Options> CODEC = YamlCodec.record(
            BOOL.required("worth-overlay"), BOOL.required("observe-recipes"),
            BOOL.required("smooth-online"), intRange(1, 1000).required("order-cap"),
            longRange(60, 31_536_000).required("order-seconds"), Options::new).strictRecords();

    static final YamlCodec<Map<Cue, Sound>> SOUNDS = enumKeyMapOf(Cue.class, YamlCodec.record(
            NON_BLANK_STRING.validate(Key::parseable, "Invalid sound key").required("type"),
            floatRange(0, 1).required("volume"), floatRange(0.5f, 2).required("pitch"),
            (type, volume, pitch) -> java.util.Objects.requireNonNull(YamlFxCodec.playerSound(type, volume, pitch)))
            .strictRecords());
    private final ConfigHandle<Map<Cue, Sound>> sounds;
    private final ConfigHandle<Options> settings;
    private final ItemPacketOverlayService overlays;
    private final ShopMarket market;
    private final PaperRecipes recipes;
    private final PoolMetricsRing players = new PoolMetricsRing();
    private volatile Map<String, Map<Locale, String>> labels = Map.of();
    private @Nullable Registration price;
    private @Nullable Registration observer;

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
        ctx.scope().own(plugin.scheduler().runAsyncRepeating(5000, 5000, this::refresh));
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
        return options().smooth() ? (int) Math.round(players.sample(System.currentTimeMillis(), count)) : count;
    }

    private synchronized void bind(Options next) {
        close();
        if (next.overlay()) price = overlays.project((viewer, world, locale, type, amount, plain) -> plain ? label(labels.get(type), locale) : null);
        if (next.recipes()) observer = overlays.observeRecipes(viewer -> recipes.changed());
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
        if (!settings.get().overlay()) return;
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
        price = null;
        observer = null;
        labels = Map.of();
    }
}
