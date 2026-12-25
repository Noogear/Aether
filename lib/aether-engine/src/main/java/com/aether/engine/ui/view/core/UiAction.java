package com.aether.engine.ui.view.core;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.CompiledText;
import com.aether.engine.ui.menu.MenuClick;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Engine-internal view control actions lowering onto {@link ActionNode.UiAction}.
 * Covers navigation, pagination, scrolling, layout switching, filtering, refreshes,
 * prompts, confirmations, and slot arming.
 */
@ThreadSafe
public sealed interface UiAction extends ActionNode.UiAction permits
        UiAction.OpenView,
        UiAction.Page,
        UiAction.Scroll,
        UiAction.SwitchLayout,
        UiAction.Filter,
        UiAction.Refresh,
        UiAction.Back,
        UiAction.Close,
        UiAction.Prompt,
        UiAction.Confirm,
        UiAction.Arm {

    int DEFAULT_PROMPT_LENGTH = 64;
    int MAX_PROMPT_LENGTH = 512;

    enum PageOp { PREV, NEXT, FIRST, LAST, EXACT }

    enum ScrollOp { PREV, NEXT, FIRST, LAST, EXACT }

    enum FilterOp { CLEAR, QUERY, CATEGORY, CATEGORY_CLEAR, SORT, SORT_TOGGLE, SORT_CLEAR, TAG, TAG_CLEAR }

    enum ClickTrigger {
        ALL, LEFT, RIGHT, SHIFT_LEFT, SHIFT_RIGHT, MIDDLE, HOTBAR_SWAP, DROP, DOUBLE_CLICK, OTHER;

        MenuClick.@Nullable Action toClickAction() {
            return switch (this) {
                case ALL -> null;
                case LEFT -> MenuClick.Action.LEFT;
                case RIGHT -> MenuClick.Action.RIGHT;
                case SHIFT_LEFT -> MenuClick.Action.SHIFT_LEFT;
                case SHIFT_RIGHT -> MenuClick.Action.SHIFT_RIGHT;
                case MIDDLE -> MenuClick.Action.MIDDLE;
                case HOTBAR_SWAP -> MenuClick.Action.HOTBAR_SWAP;
                case DROP -> MenuClick.Action.DROP;
                case DOUBLE_CLICK -> MenuClick.Action.DOUBLE_CLICK;
                case OTHER -> MenuClick.Action.OTHER;
            };
        }
    }

    /** Compiled per-click-action and {@code all} {@link ActionProgram} bindings attached to an icon or slot rule. */
    @ThreadSafe
    final class Script {

        public static final Script EMPTY = new Script(new EnumMap<>(MenuClick.Action.class), ActionProgram.EMPTY);

        private final EnumMap<MenuClick.Action, ActionProgram> byClick;
        private final ActionProgram all;

        private Script(EnumMap<MenuClick.Action, ActionProgram> byClick, ActionProgram all) {
            this.byClick = byClick;
            this.all = all;
        }

        public static Script ofAll(ActionProgram program) {
            Objects.requireNonNull(program, "program");
            return program.isEmpty() ? EMPTY : new Script(new EnumMap<>(MenuClick.Action.class), program);
        }

        public static Script ofTriggers(Map<ClickTrigger, ActionProgram> triggers) {
            Objects.requireNonNull(triggers, "triggers");
            if (triggers.isEmpty()) {
                return EMPTY;
            }
            EnumMap<MenuClick.Action, ActionProgram> map = new EnumMap<>(MenuClick.Action.class);
            ActionProgram allProg = ActionProgram.EMPTY;
            for (var entry : triggers.entrySet()) {
                ActionProgram prog = entry.getValue();
                if (prog.isEmpty()) {
                    continue;
                }
                MenuClick.Action click = entry.getKey().toClickAction();
                if (click == null) {
                    allProg = prog;
                } else {
                    map.put(click, prog);
                }
            }
            return (map.isEmpty() && allProg.isEmpty()) ? EMPTY : new Script(map, allProg);
        }

        public boolean isEmpty() { return byClick.isEmpty() && all.isEmpty(); }
        public ActionProgram all() { return all; }

        public ActionProgram resolve(MenuClick.Action action) {
            ActionProgram specific = byClick.get(Objects.requireNonNull(action, "action"));
            if (specific == null || specific.isEmpty()) {
                return all;
            }
            if (all.isEmpty()) {
                return specific;
            }
            List<ActionNode> combined = new ArrayList<>(specific.nodes().size() + all.nodes().size());
            combined.addAll(specific.nodes());
            combined.addAll(all.nodes());
            return ActionProgram.of(combined);
        }

        public List<ActionProgram> flattenPrograms() {
            List<ActionProgram> out = new ArrayList<>(byClick.size() + 1);
            if (!all.isEmpty()) {
                out.add(all);
            }
            out.addAll(byClick.values());
            return out;
        }
    }

    record OpenView(
            boolean silent,
            CompiledText targetId,
            @Nullable CompiledText layoutId,
            Map<String, CompiledText> args
    ) implements com.aether.engine.ui.view.core.UiAction {
        public OpenView {
            Objects.requireNonNull(targetId, "targetId");
            args = Map.copyOf(Objects.requireNonNull(args, "args"));
        }
    }

    record Page(@Nullable String sourceId, PageOp op, @Nullable CompiledText pageExpr) implements com.aether.engine.ui.view.core.UiAction {
        public Page {
            Objects.requireNonNull(op, "op");
        }
    }

    record Scroll(@Nullable String sourceId, ScrollOp op, @Nullable CompiledText stepExpr) implements com.aether.engine.ui.view.core.UiAction {
        public Scroll {
            Objects.requireNonNull(op, "op");
        }
    }

    record SwitchLayout(CompiledText layoutId) implements com.aether.engine.ui.view.core.UiAction {
        public SwitchLayout {
            Objects.requireNonNull(layoutId, "layoutId");
        }
    }

    record Filter(
            @Nullable String sourceId,
            FilterOp op,
            @Nullable CompiledText key,
            @Nullable CompiledText value
    ) implements com.aether.engine.ui.view.core.UiAction {
        public Filter {
            Objects.requireNonNull(op, "op");
        }
    }

    record Refresh(char[] symbols) implements com.aether.engine.ui.view.core.UiAction {
        public static final Refresh FULL = new Refresh(new char[0]);

        public Refresh {
            symbols = Objects.requireNonNull(symbols, "symbols").clone();
        }

        public boolean isFull() { return symbols.length == 0; }

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof Refresh other && Arrays.equals(symbols, other.symbols);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(symbols);
        }

        @Override
        public String toString() {
            return "Refresh[symbols=" + Arrays.toString(symbols) + "]";
        }
    }

    record Back(boolean silent) implements com.aether.engine.ui.view.core.UiAction {}

    record Close(boolean silent) implements com.aether.engine.ui.view.core.UiAction {}

    record Prompt(
            String varKey,
            CompiledText title,
            CompiledText label,
            CompiledText initial,
            int maxLength
    ) implements com.aether.engine.ui.view.core.UiAction {
        public Prompt {
            Objects.requireNonNull(varKey, "varKey");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(initial, "initial");
            if (maxLength < 1 || maxLength > MAX_PROMPT_LENGTH) {
                throw new IllegalArgumentException("maxLength must be in [1, " + MAX_PROMPT_LENGTH + "]: " + maxLength);
            }
        }
    }

    record Confirm(
            CompiledText title,
            CompiledText body,
            CompiledText confirmLabel,
            CompiledText cancelLabel
    ) implements com.aether.engine.ui.view.core.UiAction {
        public Confirm {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(confirmLabel, "confirmLabel");
            Objects.requireNonNull(cancelLabel, "cancelLabel");
        }
    }

    record Arm(long windowMillis) implements com.aether.engine.ui.view.core.UiAction {}
}
