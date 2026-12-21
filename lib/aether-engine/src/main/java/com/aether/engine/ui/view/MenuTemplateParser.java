package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlSection;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import it.unimi.dsi.fastutil.chars.Char2ObjectOpenHashMap;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Package-private YAML parser helper compiling layout grids and pre-compiled icon text for {@link MenuTemplate}. */
final class MenuTemplateParser {

    private MenuTemplateParser() {}

    static Map<String, MenuLayout> parseLayouts(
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

    static Char2ObjectOpenHashMap<MenuTemplate.IconTemplate> parseIcons(
            YamlSection iconsSec, ConfigDiagnostics diagnostics
    ) {
        Char2ObjectOpenHashMap<MenuTemplate.IconTemplate> result = new Char2ObjectOpenHashMap<>();
        if (iconsSec.isEmpty()) return result;
        for (String key : iconsSec.keys()) {
            if (key.length() != 1) {
                diagnostics.error(iconsSec, key, "Icon key must be 1 char, got '" + key + "'");
                continue;
            }
            MenuTemplate.IconTemplate icon = parseIcon(iconsSec.section(key), diagnostics);
            if (icon != null) result.put(key.charAt(0), icon);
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

    private static MenuTemplate.@Nullable IconTemplate parseIcon(YamlSection s, ConfigDiagnostics diagnostics) {
        String matRaw = s.string("material", "STONE").toUpperCase(Locale.ROOT);
        Material mat = Material.matchMaterial(matRaw);
        if (mat == null) {
            diagnostics.error(s, "material", "Unknown material '" + matRaw + "'");
            return null;
        }
        String ceRaw = s.string("craftengine", "");
        String nameRaw = s.contains("name") ? s.string("name", "") : null;
        List<String> loreRaw = s.stringList("lore");
        MenuTemplate.LoreMode mode = "APPEND".equalsIgnoreCase(s.string("lore-mode", "replace"))
                ? MenuTemplate.LoreMode.APPEND : MenuTemplate.LoreMode.REPLACE;
        CompiledRichText compiledName = nameRaw != null ? CompiledRichText.compile(nameRaw) : null;
        boolean hasPapi = compiledName != null && compiledName.hasPlaceholders();
        List<CompiledRichText> lore = new ArrayList<>(loreRaw.size());
        List<Component> staticLore = new ArrayList<>(loreRaw.size());
        for (int i = 0, n = loreRaw.size(); i < n; i++) {
            CompiledRichText rt = CompiledRichText.compile(loreRaw.get(i));
            if (rt.hasPlaceholders()) hasPapi = true;
            lore.add(rt);
            staticLore.add(rt.staticComponent());
        }
        MenuTemplate.IconText text = new MenuTemplate.IconText(
                compiledName, List.copyOf(lore), List.copyOf(staticLore), mode, hasPapi
        );
        return new MenuTemplate.IconTemplate(
                mat, ceRaw.isBlank() ? null : ceRaw, text,
                s.boolValue("glint", false), s.boolValue("hide-tooltip", false)
        );
    }
}
