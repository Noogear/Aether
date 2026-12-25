package com.aether.engine.ui.view.core;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionProgram;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderService;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Open root view template contract unified across declarative Container, Paper Dialog, and any
 * future extensible view types for shared state, plugin-isolated {@link ViewCatalog} hosting,
 * and cross-view {@code open:} validation.
 */
@ThreadSafe
public interface ViewTemplate {

    String DEFAULT_LAYOUT_ID = "default";
    String WILDCARD_TITLE_KEY = "*";
    long MAX_CLICK_DELAY_MS = 10_000L;

    String id();

    /** Normalized view mode identifier (e.g. {@code "container"}, {@code "dialog"}). */
    String mode();

    String permission();

    String defaultLayoutId();

    int layoutCount();

    boolean hasLayout(String layoutId);

    Map<String, CompiledRichText> vars();

    Set<String> sourceIds();

    @Nullable String primarySourceFor(String layoutId);

    /** Returns {@code true} when this view renders as a Paper Dialog overlay rather than a container screen. */
    default boolean isDialogOverlay() { return false; }

    /** Returns an optional fallback view ID when this view is unsupported on a client, or {@code ""}. */
    default String fallbackMenuId() { return ""; }

    void collectOpenActions(List<UiAction.OpenView> out);

    /** Validates view-specific cross-references (such as {@code dialog_list} targets) against {@code catalog}. */
    default void validateCatalogRefs(String viewId, ViewCatalog catalog, List<String> warnings) {}

    /** Opens a static instance of this template for {@code request} through {@link ViewCatalog}. */
    boolean openStatic(
            ViewCatalog.OpenRequest request,
            @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders,
            @Nullable ItemRegistry items,
            @Nullable ViewNavHub navHub
    );

    /** Recursively extracts all {@link UiAction.OpenView} nodes from an {@link ActionProgram} including branches and switches. */
    static void collectOpenActions(ActionProgram program, List<UiAction.OpenView> out) {
        List<ActionNode> nodes = program.nodes();
        for (int i = 0, n = nodes.size(); i < n; i++) {
            ActionNode act = nodes.get(i);
            if (act instanceof UiAction.OpenView open) {
                out.add(open);
            } else if (act instanceof ActionNode.Sequence seq) {
                collectOpenActions(ActionProgram.of(seq.nodes()), out);
            } else if (act instanceof ActionNode.Branch b) {
                collectOpenActions(b.actions(), out);
                collectOpenActions(b.deny(), out);
            } else if (act instanceof ActionNode.Switch sw) {
                for (ActionProgram branch : sw.cases().values()) {
                    collectOpenActions(branch, out);
                }
                if (sw.fallback() != null) {
                    collectOpenActions(sw.fallback(), out);
                }
            }
        }
    }
}
