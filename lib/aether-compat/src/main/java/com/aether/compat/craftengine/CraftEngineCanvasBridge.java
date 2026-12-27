package com.aether.compat.craftengine;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.ui.view.canvas.CanvasProviders.EmojiEntry;
import com.aether.engine.ui.view.canvas.CanvasProviders.EmojiProvider;
import com.aether.engine.ui.view.canvas.CanvasProviders.Glyph;
import com.aether.engine.ui.view.canvas.CanvasProviders.GlyphProvider;
import com.aether.engine.ui.view.canvas.CanvasProviders.OffsetProvider;
import com.aether.engine.ui.view.canvas.CanvasService;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TextReplacementConfig;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.momirealms.craftengine.bukkit.api.CraftEngineImages;
import net.momirealms.craftengine.bukkit.api.event.AsyncResourcePackCacheEvent;
import net.momirealms.craftengine.bukkit.api.event.AsyncResourcePackGenerateEvent;
import net.momirealms.craftengine.core.font.BitmapImage;
import net.momirealms.craftengine.core.font.Emoji;
import net.momirealms.craftengine.core.font.FontManager;
import net.momirealms.craftengine.core.font.Image;
import net.momirealms.craftengine.core.font.OffsetFont;
import net.momirealms.craftengine.core.plugin.CraftEngine;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Package-private CraftEngine 26.10 integration for Dialog Canvas:
 * <ol>
 *   <li>Registers Aether's external canvas base-asset directory via {@link AsyncResourcePackCacheEvent};</li>
 *   <li>Triggers {@link CraftEnginePackScanner} on {@link AsyncResourcePackGenerateEvent};</li>
 *   <li>Bridges CraftEngine {@link OffsetFont}, {@link CraftEngineImages}, pack font metrics,
 *       and cached {@link Emoji} entries directly into native Paper Adventure {@code font + codepoint}
 *       components so CraftEngine's dialog listener skips redundant packet rewriting.</li>
 * </ol>
 */
final class CraftEngineCanvasBridge implements Listener {

    private record CachedEmoji(EmojiEntry entry, String[] keywords, TextReplacementConfig[] replacements) {}

    private final @Nullable CanvasService canvas;
    private final CraftEnginePackScanner scanner;
    private final CraftEngineEmojiProvider emojis = new CraftEngineEmojiProvider();

    private CraftEngineCanvasBridge(@Nullable CanvasService canvas, CraftEnginePackScanner scanner) {
        this.canvas = canvas;
        this.scanner = scanner;
    }

    static CraftEngineCanvasBridge attach(Plugin hostPlugin, @Nullable CanvasService canvas, CraftEnginePackScanner scanner) {
        CraftEngineCanvasBridge bridge = new CraftEngineCanvasBridge(canvas, scanner);
        hostPlugin.getServer().getPluginManager().registerEvents(bridge, hostPlugin);
        return bridge;
    }

    Registration registerProviders() {
        if (canvas == null) {
            return () -> {
                HandlerList.unregisterAll(this);
                emojis.invalidate();
            };
        }
        Registration offReg = canvas.registerOffsetProvider(offsetProvider());
        Registration glyphReg = canvas.registerGlyphProvider(glyphProvider());
        Registration metricsReg = canvas.registerFontMetricsProvider(scanner);
        Registration emojiReg = canvas.registerEmojiProvider(emojis);
        return () -> {
            HandlerList.unregisterAll(this);
            emojis.invalidate();
            emojiReg.close();
            metricsReg.close();
            glyphReg.close();
            offReg.close();
        };
    }

    void invalidateCaches() {
        emojis.invalidate();
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onPackCache(AsyncResourcePackCacheEvent event) {
        if (canvas == null) return;
        Path dir = canvas.packDirectory();
        if (dir == null) return;
        canvas.ensurePackWritten();
        event.registerExternalResourcePack(dir);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPackGenerate(AsyncResourcePackGenerateEvent event) {
        scanner.scanGenerated(event.resourcePackFolder(), event.zipFilePath());
        emojis.invalidate();
    }

    private OffsetProvider offsetProvider() {
        return pixels -> {
            FontManager fm = fontManagerOrNull();
            if (fm == null) return null;
            OffsetFont offsetFont = fm.offsetFont();
            if (offsetFont == null) return null;
            String raw = fm.createRawOffsets(pixels);
            if (raw == null || raw.isEmpty()) return Component.empty();
            var ceFont = offsetFont.font();
            Key fontKey = Key.key(ceFont.namespace(), ceFont.value());
            return Component.text(raw).font(fontKey).decoration(TextDecoration.BOLD, false);
        };
    }

    private GlyphProvider glyphProvider() {
        return (id, yOffset) -> {
            if (id.isEmpty() || id.startsWith("builtin/") || "hit".equals(id)) return null;
            net.momirealms.craftengine.core.util.Key ceKey = CraftEngineItemBridge.toCeKey(id);
            if (ceKey == null) return null;
            Image img = CraftEngineImages.byId(ceKey);
            if (!(img instanceof BitmapImage bi) || bi.rows() <= 0 || bi.columns() <= 0) return null;
            int cp = bi.codepointAt(0, 0);
            Key fontKey = Key.key(bi.font().namespace(), bi.font().value());
            float measured = scanner.advance(cp);
            int width = measured > 0.0F ? Math.round(measured) : Math.max(1, bi.height());
            return new Glyph(Character.toString(cp), fontKey, width);
        };
    }

    private static @Nullable Component resolveEmojiGlyph(Emoji emoji) {
        String imgRef = emoji.emojiImage();
        if (imgRef == null || imgRef.isBlank()) return null;
        String clean = stripImageTag(imgRef.strip());
        net.momirealms.craftengine.core.util.Key ceKey = CraftEngineItemBridge.toCeKey(clean);
        if (ceKey == null) return null;
        Image img = CraftEngineImages.byId(ceKey);
        if (!(img instanceof BitmapImage bi) || bi.rows() <= 0 || bi.columns() <= 0) return null;
        Key fontKey = Key.key(bi.font().namespace(), bi.font().value());
        return Component.text(Character.toString(bi.codepointAt(0, 0)))
                .font(fontKey)
                .decoration(TextDecoration.BOLD, false);
    }

    private static String stripImageTag(String raw) {
        return (raw.startsWith("<image:") && raw.endsWith(">")) ? raw.substring(7, raw.length() - 1).strip() : raw;
    }

    private static @Nullable FontManager fontManagerOrNull() {
        CraftEngine ce = CraftEngine.instance();
        return ce != null ? ce.fontManager() : null;
    }

    private static final class CraftEngineEmojiProvider implements EmojiProvider {

        private volatile @Nullable List<CachedEmoji> cache;

        void invalidate() {
            cache = null;
        }

        @Override
        public Component replaceEmojis(Component input, @Nullable Player viewer) {
            List<CachedEmoji> snapshot = snapshot();
            if (snapshot.isEmpty()) return input;
            String plain = fastPlain(input);
            if (plain.isEmpty()) return input;
            Component out = input;
            for (int i = 0, n = snapshot.size(); i < n; i++) {
                CachedEmoji item = snapshot.get(i);
                if (!hasPermission(viewer, item.entry().permission())) continue;
                out = applyIfMatched(out, plain, item);
            }
            return out;
        }

        @Override
        public List<EmojiEntry> availableEmojis(@Nullable Player viewer) {
            List<CachedEmoji> snapshot = snapshot();
            if (snapshot.isEmpty()) return List.of();
            List<EmojiEntry> out = new ArrayList<>(snapshot.size());
            for (int i = 0, n = snapshot.size(); i < n; i++) {
                EmojiEntry entry = snapshot.get(i).entry();
                if (hasPermission(viewer, entry.permission())) out.add(entry);
            }
            return out.isEmpty() ? List.of() : List.copyOf(out);
        }

        private List<CachedEmoji> snapshot() {
            List<CachedEmoji> current = cache;
            if (current != null) return current;
            List<CachedEmoji> built = buildSnapshot();
            cache = built;
            return built;
        }

        private static List<CachedEmoji> buildSnapshot() {
            FontManager fm = fontManagerOrNull();
            if (fm == null) return List.of();
            Map<net.momirealms.craftengine.core.util.Key, Emoji> map = fm.emojis();
            if (map == null || map.isEmpty()) return List.of();
            List<CachedEmoji> out = new ArrayList<>(map.size());
            for (var entry : map.entrySet()) {
                CachedEmoji built = buildEntry(entry.getKey(), entry.getValue());
                if (built != null) out.add(built);
            }
            return out.isEmpty() ? List.of() : List.copyOf(out);
        }

        private static @Nullable CachedEmoji buildEntry(net.momirealms.craftengine.core.util.Key key, Emoji emoji) {
            Component glyph = resolveEmojiGlyph(emoji);
            if (glyph == null) return null;
            List<String> rawKws = emoji.keywords() != null ? emoji.keywords() : List.of();
            List<String> validKws = new ArrayList<>(rawKws.size());
            for (int i = 0, n = rawKws.size(); i < n; i++) {
                String kw = rawKws.get(i);
                if (!kw.isEmpty()) validKws.add(kw);
            }
            String[] kwArr = validKws.toArray(String[]::new);
            TextReplacementConfig[] cfgArr = new TextReplacementConfig[kwArr.length];
            for (int i = 0; i < kwArr.length; i++) {
                cfgArr[i] = TextReplacementConfig.builder().matchLiteral(kwArr[i]).replacement(glyph).build();
            }
            String id = key.namespace() + ":" + key.value();
            String perm = emoji.permission() != null ? emoji.permission() : "";
            return new CachedEmoji(new EmojiEntry(id, validKws, perm, glyph), kwArr, cfgArr);
        }

        private static Component applyIfMatched(Component current, String plain, CachedEmoji item) {
            Component out = current;
            String[] kws = item.keywords();
            for (int i = 0; i < kws.length; i++) {
                if (plain.indexOf(kws[i]) >= 0) {
                    out = out.replaceText(item.replacements()[i]);
                }
            }
            return out;
        }

        private static boolean hasPermission(@Nullable Player viewer, String perm) {
            return viewer == null || perm.isEmpty() || viewer.hasPermission(perm);
        }

        private static String fastPlain(Component input) {
            if (input instanceof TextComponent tc && tc.children().isEmpty()) return tc.content();
            return PlainTextComponentSerializer.plainText().serialize(input);
        }
    }
}
