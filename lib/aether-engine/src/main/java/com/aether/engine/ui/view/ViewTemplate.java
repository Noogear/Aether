package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.text.CompiledRichText;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sealed root view template contract unified across declarative Chest ({@link MenuTemplate}) and
 * Paper Dialog ({@link DialogTemplate}) YAML views for shared state management, plugin-isolated
 * {@link MenuCatalog} hosting, and cross-view {@code open:} validation.
 */
@ThreadSafe
public sealed interface ViewTemplate permits MenuTemplate, DialogTemplate {

    enum ViewMode { CHEST, DIALOG }

    String id();

    ViewMode mode();

    String permission();

    String defaultLayoutId();

    int layoutCount();

    boolean hasLayout(String layoutId);

    Map<String, CompiledRichText> vars();

    Set<String> sourceIds();

    @Nullable String primarySourceFor(String layoutId);

    void collectOpenActions(List<MenuAction.OpenMenu> out);

    /** Appends any {@code dialog_list} references declared by this template (no-op for Chest menus). */
    default void collectDialogRefs(List<DialogElements.DialogRef> out) {}

    /** Returns an optional fallback Chest menu ID when this view is unsupported, or {@code ""}. */
    default String fallbackMenuId() { return ""; }

    /** Dispatches YAML view documents to {@link MenuTemplate} (default) or {@link DialogTemplate} by {@code mode}. */
    static YamlCodec<ViewTemplate> codec() {
        return ViewTemplate::decodeView;
    }

    /** Recursively extracts all {@link MenuAction.OpenMenu} nodes from an action list including branches. */
    static void collectOpenActions(List<MenuAction> actions, List<MenuAction.OpenMenu> out) {
        for (int i = 0, n = actions.size(); i < n; i++) {
            MenuAction act = actions.get(i);
            if (act instanceof MenuAction.OpenMenu open) {
                out.add(open);
            } else if (act instanceof MenuAction.Branch b) {
                collectOpenActions(b.actions(), out);
                collectOpenActions(b.deny(), out);
            }
        }
    }

    private static @Nullable ViewTemplate decodeView(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Expected YAML mapping for ViewTemplate");
            return null;
        }
        YamlNode modeNode = mapping.childAdaptive("mode");
        if (modeNode == null) return MenuTemplate.codec().decode(mapping, diag);
        ViewMode parsed = YamlCodec.enumOf(ViewMode.class).decode(modeNode, diag);
        if (parsed == null) return null;
        return parsed == ViewMode.DIALOG
                ? DialogTemplate.codec().decode(mapping, diag)
                : MenuTemplate.codec().decode(mapping, diag);
    }
}
