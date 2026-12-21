package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlSection;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Lean declarative YAML menu skin &amp; layout template parsed from {@link YamlSection}
 * (zero reflection, zero heavy YAML scripting). Pre-compiles static titles and icon text once
 * at load time (O(1) zero-parse rendering) and can directly materialize a themed {@link MenuScreen}
 * via {@link #createScreen} / {@link #createDefaultScreen}.
 */
public final class MenuTemplate {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    public enum LoreMode {
        REPLACE,
        APPEND
    }

    /** Declarative icon skin with pre-compiled static Adventure components. */
    public record IconTemplate(
            Material material,
            @Nullable String craftEngineId,
            @Nullable String nameTemplate,
            @Nullable Component staticName,
            List<String> loreTemplates,
            List<Component> staticLore,
            boolean glint,
            boolean hideTooltip,
            LoreMode loreMode
    ) {
        /** Materializes a standalone {@link ItemStack} via zero-{@code ItemMeta} {@link ItemFactory}. */
        public ItemStack render(@Nullable Player player, TagResolver... resolvers) {
            ItemFactory factory = craftEngineId != null
                    ? ItemFactory.ofCraftEngine(craftEngineId, player, material)
                    : ItemFactory.of(material);
            return applyOverlay(factory, null, resolvers);
        }

        /** Decorates an existing prototype item (honoring {@link LoreMode#APPEND} to preserve item lore). */
        public ItemStack applyTo(ItemStack prototype, TagResolver... resolvers) {
            Objects.requireNonNull(prototype, "prototype");
            List<Component> existingLore = null;
            if (loreMode == LoreMode.APPEND && !loreTemplates.isEmpty()) {
                ItemLore current = prototype.getData(DataComponentTypes.LORE);
                if (current != null) existingLore = current.lines();
            }
            return applyOverlay(ItemFactory.of(prototype), existingLore, resolvers);
        }

        private ItemStack applyOverlay(
                ItemFactory factory, @Nullable List<Component> prefixLore, TagResolver... resolvers
        ) {
            Component name = resolveName(resolvers);
            if (name != null) factory.name(name);
            List<Component> resolvedLore = resolveLore(prefixLore, resolvers);
            if (resolvedLore != null) factory.lore(resolvedLore);
            if (glint) factory.glint(true);
            if (hideTooltip) factory.hideTooltip(true);
            return factory.build();
        }

        private @Nullable Component resolveName(TagResolver[] resolvers) {
            if (nameTemplate == null) return null;
            return resolvers.length == 0 ? staticName : MINI.deserialize(nameTemplate, resolvers);
        }

        private @Nullable List<Component> resolveLore(@Nullable List<Component> prefix, TagResolver[] resolvers) {
            if (loreTemplates.isEmpty()) return null;
            List<Component> base = resolvers.length == 0 ? staticLore : renderTemplates(loreTemplates, resolvers);
            if (prefix == null || prefix.isEmpty()) return base;
            List<Component> combined = new ArrayList<>(prefix.size() + base.size());
            combined.addAll(prefix);
            combined.addAll(base);
            return combined;
        }
    }

    private final String titleTemplate;
    private final Component staticTitle;
    private final String defaultLayoutId;
    private final Map<String, MenuLayout> layouts;
    private final Map<Character, IconTemplate> icons;
    private final long minClickDelayMs;

    private MenuTemplate(
            String titleTemplate,
            Component staticTitle,
            String defaultLayoutId,
            Map<String, MenuLayout> layouts,
            Map<Character, IconTemplate> icons,
            long minClickDelayMs
    ) {
        this.titleTemplate = titleTemplate;
        this.staticTitle = staticTitle;
        this.defaultLayoutId = defaultLayoutId;
        this.layouts = Map.copyOf(layouts);
        this.icons = Map.copyOf(icons);
        this.minClickDelayMs = Math.max(0L, minClickDelayMs);
    }

    /** Parses and validates a {@link MenuTemplate} from a {@link YamlSection}, throwing on error. */
    public static MenuTemplate parse(YamlSection root) {
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        MenuTemplate parsed = parse(root, diagnostics);
        diagnostics.throwIfErrors(root.sourceName());
        return Objects.requireNonNull(parsed);
    }

    /**
     * Parses a {@link MenuTemplate} collecting all path/line-aware errors into {@code diagnostics}
     * (compatible with {@link com.aether.core.config.ConfigDirectoryHandle} multi-file packs).
     */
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
        Map<String, MenuLayout> parsedLayouts = parseLayouts(root, explicitKind, diagnostics);
        if (parsedLayouts.isEmpty()) return null;
        String defaultId = root.string("options.default-layout", parsedLayouts.keySet().iterator().next());
        if (!parsedLayouts.containsKey(defaultId)) {
            diagnostics.error(root, "options.default-layout", "Default layout '" + defaultId + "' not found in layout map");
            return null;
        }
        Map<Character, IconTemplate> parsedIcons = parseIcons(root.section("icons"), diagnostics);
        if (diagnostics.hasErrors()) return null;
        return new MenuTemplate(title, MINI.deserialize(title), defaultId, parsedLayouts, parsedIcons, clickDelay);
    }

    public String titleTemplate() { return titleTemplate; }

    /** O(1) cached title when no dynamic resolvers are provided; otherwise resolves with MiniMessage. */
    public Component renderTitle(TagResolver... resolvers) {
        return resolvers.length == 0 ? staticTitle : MINI.deserialize(titleTemplate, resolvers);
    }

    public String defaultLayoutId() { return defaultLayoutId; }
    public MenuLayout defaultLayout() { return Objects.requireNonNull(layouts.get(defaultLayoutId)); }
    public @Nullable MenuLayout layout(String tabId) { return layouts.get(tabId); }
    public Map<String, MenuLayout> layouts() { return layouts; }
    public @Nullable IconTemplate icon(char symbol) { return icons.get(symbol); }
    public long minClickDelayMs() { return minClickDelayMs; }

    /** Materializes a {@link MenuScreen} from the default layout, painting every declared static icon. */
    public MenuScreen createDefaultScreen(@Nullable Player viewer, TagResolver... resolvers) {
        return createScreen(defaultLayoutId, viewer, resolvers);
    }

    /** Materializes a {@link MenuScreen} from {@code layoutId}, painting every declared static icon. */
    public MenuScreen createScreen(String layoutId, @Nullable Player viewer, TagResolver... resolvers) {
        return createScreen(layoutId, (sym, icon) -> icon.render(viewer, resolvers), resolvers);
    }

    /**
     * Materializes a {@link MenuScreen} from {@code layoutId} using a custom icon renderer
     * (returning {@code null} skips painting a symbol so callers can attach dynamic buttons).
     */
    public MenuScreen createScreen(
            String layoutId,
            BiFunction<Character, IconTemplate, @Nullable ItemStack> iconRenderer,
            TagResolver... resolvers
    ) {
        Objects.requireNonNull(layoutId, "layoutId");
        Objects.requireNonNull(iconRenderer, "iconRenderer");
        MenuLayout target = layouts.get(layoutId);
        if (target == null) throw new IllegalArgumentException("Unknown layoutId: " + layoutId);
        MenuScreen screen = MenuScreen.fromLayout(target, renderTitle(resolvers))
                .clickThrottleMillis(minClickDelayMs);
        for (char symbol : target.symbols()) {
            IconTemplate icon = icons.get(symbol);
            if (icon == null) continue;
            ItemStack rendered = iconRenderer.apply(symbol, icon);
            if (rendered != null) screen.fillSymbol(target, symbol, rendered, null);
        }
        return screen;
    }

    private static List<Component> renderTemplates(List<String> templates, TagResolver[] resolvers) {
        List<Component> out = new ArrayList<>(templates.size());
        for (int i = 0, n = templates.size(); i < n; i++) {
            out.add(MINI.deserialize(templates.get(i), resolvers));
        }
        return List.copyOf(out);
    }

    private static Map<String, MenuLayout> parseLayouts(
            YamlSection root, @Nullable MenuKind explicitKind, ConfigDiagnostics diagnostics
    ) {
        List<String> flatRows = root.stringList("layout");
        if (!flatRows.isEmpty()) {
            MenuLayout compiled = compileRows(root, "layout", explicitKind, flatRows, diagnostics);
            return compiled != null ? Map.of("default", compiled) : Map.of();
        }
        YamlSection tabMap = root.section("layout");
        if (tabMap.isEmpty()) {
            diagnostics.error(root, "layout", "MenuTemplate requires a non-empty 'layout' list or named tab map");
            return Map.of();
        }
        Map<String, MenuLayout> result = new LinkedHashMap<>();
        MenuKind uniformKind = explicitKind;
        for (String tabId : tabMap.keys()) {
            List<String> rows = tabMap.stringList(tabId);
            if (rows.isEmpty()) {
                diagnostics.error(tabMap, tabId, "Empty layout rows for tab '" + tabId + "'");
                continue;
            }
            MenuLayout compiled = compileRows(tabMap, tabId, uniformKind, rows, diagnostics);
            if (compiled == null) continue;
            if (uniformKind == null) uniformKind = compiled.kind();
            else if (compiled.kind() != uniformKind) {
                diagnostics.error(tabMap, tabId, "Tab '" + tabId + "' kind " + compiled.kind() + " mismatches " + uniformKind);
                continue;
            }
            result.put(tabId, compiled);
        }
        return result;
    }

    private static @Nullable MenuLayout compileRows(
            YamlSection owner, String key, @Nullable MenuKind kind, List<String> rows, ConfigDiagnostics diagnostics
    ) {
        try {
            String[] arr = rows.toArray(String[]::new);
            return kind != null ? MenuLayout.of(kind, arr) : MenuLayout.of(arr);
        } catch (IllegalArgumentException ex) {
            diagnostics.error(owner, key, ex.getMessage() != null ? ex.getMessage() : "Invalid layout");
            return null;
        }
    }

    private static Map<Character, IconTemplate> parseIcons(YamlSection iconsSec, ConfigDiagnostics diagnostics) {
        if (iconsSec.isEmpty()) return Map.of();
        Map<Character, IconTemplate> result = new LinkedHashMap<>();
        for (String key : iconsSec.keys()) {
            if (key.length() != 1) {
                diagnostics.error(iconsSec, key, "Icon key must be 1 char, got '" + key + "'");
                continue;
            }
            IconTemplate icon = parseIcon(iconsSec.section(key), diagnostics);
            if (icon != null) result.put(key.charAt(0), icon);
        }
        return result;
    }

    private static @Nullable IconTemplate parseIcon(YamlSection s, ConfigDiagnostics diagnostics) {
        String matRaw = s.string("material", "STONE").toUpperCase(Locale.ROOT);
        Material mat = Material.matchMaterial(matRaw);
        if (mat == null) {
            diagnostics.error(s, "material", "Unknown material '" + matRaw + "'");
            return null;
        }
        String ceRaw = s.string("craftengine", "");
        String nameRaw = s.contains("name") ? s.string("name", "") : null;
        List<String> loreRaw = s.stringList("lore");
        LoreMode mode = "APPEND".equalsIgnoreCase(s.string("lore-mode", "replace")) ? LoreMode.APPEND : LoreMode.REPLACE;
        return new IconTemplate(
                mat, ceRaw.isBlank() ? null : ceRaw, nameRaw,
                nameRaw != null ? MINI.deserialize(nameRaw) : null, loreRaw,
                loreRaw.isEmpty() ? List.of() : renderTemplates(loreRaw, new TagResolver[0]),
                s.boolValue("glint", false), s.boolValue("hide-tooltip", false), mode
        );
    }
}
