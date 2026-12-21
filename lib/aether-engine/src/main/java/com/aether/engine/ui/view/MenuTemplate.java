package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlSection;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import it.unimi.dsi.fastutil.chars.Char2ObjectOpenHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;

/**
 * Lean declarative YAML menu skin &amp; layout template composing {@link ItemSpec} directly so
 * every menu icon inherits full MC 26.3 DataComponent support, {@code ItemRegistry} custom items,
 * static NMS prototype copying, and frame-scoped {@link PlaceholderEvalScope} deduplication.
 */
public final class MenuTemplate {

    public enum LoreMode { REPLACE, APPEND }

    /** Unboxed per-symbol renderer callback for {@link #createScreen}. */
    @FunctionalInterface
    public interface IconRenderer {
        @Nullable ItemStack render(char symbol, IconTemplate icon);
    }

    /** Declarative menu icon wrapping a full {@link ItemSpec} with overlay {@link LoreMode}. */
    public record IconTemplate(ItemSpec spec, LoreMode loreMode) {

        public IconTemplate {
            Objects.requireNonNull(spec, "spec");
            Objects.requireNonNull(loreMode, "loreMode");
        }

        public Material material() { return spec.material(); }
        public ItemSpec.TextPart text() { return spec.text(); }

        /** Materializes a standalone {@link ItemStack} via {@link ItemSpec#build}. */
        public ItemStack render(@Nullable Player player, TagResolver... resolvers) {
            return spec.build(player, resolvers);
        }

        /** Materializes a standalone {@link ItemStack} resolving placeholders via {@link CompiledRichText}. */
        public ItemStack render(
                @Nullable PlaceholderService placeholders, @Nullable Player player, TagResolver... resolvers
        ) {
            return spec.build(placeholders, player, resolvers);
        }

        /** Decorates an existing prototype item (honoring {@link LoreMode#APPEND}). */
        public ItemStack applyTo(ItemStack prototype, TagResolver... resolvers) {
            return spec.applyOverlay(prototype, loreMode == LoreMode.APPEND, null, null, resolvers);
        }

        /** Decorates an existing prototype item resolving placeholders via {@link CompiledRichText}. */
        public ItemStack applyTo(
                ItemStack prototype, @Nullable PlaceholderService placeholders,
                @Nullable Player viewer, TagResolver... resolvers
        ) {
            return spec.applyOverlay(prototype, loreMode == LoreMode.APPEND, placeholders, viewer, resolvers);
        }
    }

    private final CompiledRichText titleRichText;
    private final String defaultLayoutId;
    private final Map<String, MenuLayout> layouts;
    private final Char2ObjectOpenHashMap<IconTemplate> icons;
    private final long minClickDelayMs;

    private MenuTemplate(
            CompiledRichText titleRichText,
            String defaultLayoutId,
            Map<String, MenuLayout> layouts,
            Char2ObjectOpenHashMap<IconTemplate> icons,
            long minClickDelayMs
    ) {
        this.titleRichText = titleRichText;
        this.defaultLayoutId = defaultLayoutId;
        this.layouts = Map.copyOf(layouts);
        this.icons = icons;
        this.minClickDelayMs = Math.max(0L, minClickDelayMs);
    }

    /** Parses and validates a {@link MenuTemplate} from a {@link YamlSection}, throwing on error. */
    public static MenuTemplate parse(YamlSection root) {
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        MenuTemplate parsed = parse(root, diagnostics);
        diagnostics.throwIfErrors(root.sourceName());
        return Objects.requireNonNull(parsed);
    }

    /** Parses a {@link MenuTemplate} collecting all path/line-aware errors into {@code diagnostics}. */
    public static @Nullable MenuTemplate parse(YamlSection root, ConfigDiagnostics diagnostics) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(diagnostics, "diagnostics");
        String title = root.string("title", "Menu");
        long clickDelay = diagnostics.requireLongInRange(
                root, "options.min-click-delay", 0L, 10_000L, MenuScreen.DEFAULT_CLICK_THROTTLE_MS
        );
        MenuKind explicitKind = root.contains("kind")
                ? diagnostics.requireEnum(root, "kind", MenuKind.class, MenuKind.CHEST_3)
                : null;
        Map<String, MenuLayout> parsedLayouts = MenuTemplateParser.parseLayouts(root, explicitKind, diagnostics);
        if (parsedLayouts.isEmpty()) return null;
        String defaultId = root.string("options.default-layout", parsedLayouts.keySet().iterator().next());
        if (!parsedLayouts.containsKey(defaultId)) {
            diagnostics.error(root, "options.default-layout", "Default layout '" + defaultId + "' not found in layout map");
            return null;
        }
        Char2ObjectOpenHashMap<IconTemplate> parsedIcons = MenuTemplateParser.parseIcons(root.section("icons"), diagnostics);
        if (diagnostics.hasErrors()) return null;
        return new MenuTemplate(CompiledRichText.compile(title), defaultId, parsedLayouts, parsedIcons, clickDelay);
    }

    public String titleTemplate() { return titleRichText.raw(); }
    public CompiledRichText titleRichText() { return titleRichText; }

    public Component renderTitle(TagResolver... resolvers) {
        return titleRichText.render(resolvers);
    }

    public Component renderTitle(
            @Nullable PlaceholderService placeholders, @Nullable Player viewer, TagResolver... resolvers
    ) {
        return titleRichText.render(placeholders, viewer, viewer, resolvers);
    }

    public String defaultLayoutId() { return defaultLayoutId; }
    public MenuLayout defaultLayout() { return Objects.requireNonNull(layouts.get(defaultLayoutId)); }
    public @Nullable MenuLayout layout(String tabId) { return layouts.get(tabId); }
    public Map<String, MenuLayout> layouts() { return layouts; }
    public @Nullable IconTemplate icon(char symbol) { return icons.get(symbol); }
    public long minClickDelayMs() { return minClickDelayMs; }

    public MenuScreen createScreen(String layoutId, IconRenderer iconRenderer, TagResolver... resolvers) {
        return createScreen(layoutId, null, null, iconRenderer, resolvers);
    }

    /**
     * Materializes a {@link MenuScreen} from {@code layoutId} wrapped in {@link PlaceholderEvalScope}
     * so repeated placeholders across the title and every slot icon are evaluated at most once.
     */
    public MenuScreen createScreen(
            String layoutId,
            @Nullable PlaceholderService placeholders,
            @Nullable Player viewer,
            IconRenderer iconRenderer,
            TagResolver... resolvers
    ) {
        Objects.requireNonNull(layoutId, "layoutId");
        Objects.requireNonNull(iconRenderer, "iconRenderer");
        MenuLayout target = layouts.get(layoutId);
        if (target == null) throw new IllegalArgumentException("Unknown layoutId: " + layoutId);
        return PlaceholderEvalScope.call(() -> {
            MenuScreen screen = MenuScreen.create(target.kind(), renderTitle(placeholders, viewer, resolvers))
                    .clickThrottleMillis(minClickDelayMs);
            for (char symbol : target.symbols()) {
                IconTemplate icon = icons.get(symbol);
                if (icon == null) continue;
                ItemStack rendered = iconRenderer.render(symbol, icon);
                if (rendered != null) screen.fillSymbol(target, symbol, rendered, null);
            }
            return screen;
        });
    }
}
