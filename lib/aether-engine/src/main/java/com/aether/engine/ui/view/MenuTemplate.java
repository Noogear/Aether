package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlSection;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import it.unimi.dsi.fastutil.chars.Char2ObjectOpenHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Lean declarative YAML menu skin &amp; layout template parsed from {@link YamlSection}
 * (zero reflection, zero heavy YAML scripting). Pre-compiles titles and icon text into
 * {@link CompiledRichText} at load time and wraps full-screen rendering
 * in {@link PlaceholderEvalScope} so repeated placeholders across title and icons execute once.
 */
public final class MenuTemplate {

    public enum LoreMode { REPLACE, APPEND }

    /** Unboxed per-symbol renderer callback for {@link #createScreen}. */
    @FunctionalInterface
    public interface IconRenderer {
        @Nullable ItemStack render(char symbol, IconTemplate icon);
    }

    /** Pre-compiled {@link CompiledRichText} text payload for an {@link IconTemplate}. */
    public record IconText(
            @Nullable CompiledRichText name,
            List<CompiledRichText> lore,
            List<Component> staticLore,
            LoreMode loreMode,
            boolean hasPlaceholders
    ) {
        public IconText {
            lore = List.copyOf(Objects.requireNonNull(lore, "lore"));
            staticLore = List.copyOf(Objects.requireNonNull(staticLore, "staticLore"));
            Objects.requireNonNull(loreMode, "loreMode");
        }

        public @Nullable Component resolveName(
                @Nullable PlaceholderService placeholders, @Nullable Player viewer, TagResolver[] resolvers
        ) {
            return name == null ? null : name.render(placeholders, viewer, viewer, resolvers);
        }

        public @Nullable List<Component> resolveLore(
                @Nullable List<Component> prefix,
                @Nullable PlaceholderService placeholders,
                @Nullable Player viewer,
                TagResolver[] resolvers
        ) {
            if (lore.isEmpty()) return null;
            boolean staticHit = resolvers.length == 0 && (placeholders == null || !hasPlaceholders);
            List<Component> base = staticHit ? staticLore : renderLore(lore, placeholders, viewer, resolvers);
            if (prefix == null || prefix.isEmpty()) return base;
            List<Component> combined = new ArrayList<>(prefix.size() + base.size());
            combined.addAll(prefix);
            combined.addAll(base);
            return combined;
        }
    }

    /** Declarative icon skin with pre-compiled {@link CompiledRichText} components. */
    public record IconTemplate(
            Material material,
            @Nullable String craftEngineId,
            IconText text,
            boolean glint,
            boolean hideTooltip
    ) {
        /** Materializes a standalone {@link ItemStack} via zero-{@code ItemMeta} {@link ItemFactory}. */
        public ItemStack render(@Nullable Player player, TagResolver... resolvers) {
            return render(null, player, resolvers);
        }

        /** Materializes a standalone {@link ItemStack} resolving placeholders via {@link CompiledRichText}. */
        public ItemStack render(
                @Nullable PlaceholderService placeholders, @Nullable Player player, TagResolver... resolvers
        ) {
            if (placeholders != null && text.hasPlaceholders() && !PlaceholderEvalScope.isActive()) {
                return PlaceholderEvalScope.call(() -> renderDirect(placeholders, player, resolvers));
            }
            return renderDirect(placeholders, player, resolvers);
        }

        /** Decorates an existing prototype item (honoring {@link LoreMode#APPEND}). */
        public ItemStack applyTo(ItemStack prototype, TagResolver... resolvers) {
            return applyTo(prototype, null, null, resolvers);
        }

        /** Decorates an existing prototype item resolving placeholders via {@link CompiledRichText}. */
        public ItemStack applyTo(
                ItemStack prototype, @Nullable PlaceholderService placeholders,
                @Nullable Player viewer, TagResolver... resolvers
        ) {
            Objects.requireNonNull(prototype, "prototype");
            if (placeholders != null && text.hasPlaceholders() && !PlaceholderEvalScope.isActive()) {
                return PlaceholderEvalScope.call(() -> applyToDirect(prototype, placeholders, viewer, resolvers));
            }
            return applyToDirect(prototype, placeholders, viewer, resolvers);
        }

        private ItemStack renderDirect(
                @Nullable PlaceholderService placeholders, @Nullable Player player, TagResolver[] resolvers
        ) {
            ItemFactory factory = craftEngineId != null
                    ? ItemFactory.ofCraftEngine(craftEngineId, player, material)
                    : ItemFactory.of(material);
            return applyOverlay(factory, null, placeholders, player, resolvers);
        }

        private ItemStack applyToDirect(
                ItemStack prototype, @Nullable PlaceholderService placeholders,
                @Nullable Player viewer, TagResolver[] resolvers
        ) {
            List<Component> existingLore = null;
            if (text.loreMode() == LoreMode.APPEND && !text.lore().isEmpty()) {
                ItemLore current = prototype.getData(DataComponentTypes.LORE);
                if (current != null) existingLore = current.lines();
            }
            return applyOverlay(ItemFactory.of(prototype), existingLore, placeholders, viewer, resolvers);
        }

        private ItemStack applyOverlay(
                ItemFactory factory, @Nullable List<Component> prefixLore,
                @Nullable PlaceholderService placeholders, @Nullable Player viewer, TagResolver[] resolvers
        ) {
            Component name = text.resolveName(placeholders, viewer, resolvers);
            if (name != null) factory.name(name);
            List<Component> resolvedLore = text.resolveLore(prefixLore, placeholders, viewer, resolvers);
            if (resolvedLore != null) factory.lore(resolvedLore);
            if (glint) factory.glint(true);
            if (hideTooltip) factory.hideTooltip(true);
            return factory.build();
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

    /** O(1) cached title when no dynamic resolvers are provided; otherwise resolves with MiniMessage. */
    public Component renderTitle(TagResolver... resolvers) {
        return titleRichText.render(resolvers);
    }

    /** Renders the pre-compiled title resolving placeholders via {@link CompiledRichText}. */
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

    /** Materializes a {@link MenuScreen} wrapped in a {@link PlaceholderEvalScope} frame. */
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

    private static List<Component> renderLore(
            List<CompiledRichText> templates, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, TagResolver[] resolvers
    ) {
        List<Component> out = new ArrayList<>(templates.size());
        for (int i = 0, n = templates.size(); i < n; i++) {
            out.add(templates.get(i).render(placeholders, viewer, viewer, resolvers));
        }
        return List.copyOf(out);
    }
}
