package com.aether.engine.ui.view.core;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.menu.MenuClick;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pre-compiled declarative menu action AST covering 22 atomic actions across 5 orthogonal
 * categories (including pagination and arbitrary-step scrolling) plus structured {@link Branch}
 * conditional reaction blocks.
 */
@ThreadSafe
public sealed interface ViewAction permits
        ViewAction.PlayerCmd,
        ViewAction.ConsoleCmd,
        ViewAction.OpenView,
        ViewAction.Page,
        ViewAction.Scroll,
        ViewAction.SwitchLayout,
        ViewAction.Filter,
        ViewAction.Refresh,
        ViewAction.Back,
        ViewAction.Close,
        ViewAction.Prompt,
        ViewAction.Confirm,
        ViewAction.Arm,
        ViewAction.SetVar,
        ViewAction.ToggleVar,
        ViewAction.IncVar,
        ViewAction.Delay,
        ViewAction.Return,
        ViewAction.Message,
        ViewAction.ActionBar,
        ViewAction.Title,
        ViewAction.Sound,
        ViewAction.Branch {

    int DEFAULT_PROMPT_LENGTH = 64;
    int MAX_PROMPT_LENGTH = 512;
    int DEFAULT_TITLE_FADE_IN = 10;
    int DEFAULT_TITLE_STAY = 40;
    int DEFAULT_TITLE_FADE_OUT = 10;
    int MAX_TITLE_FADE = 200;
    int MAX_TITLE_STAY = 600;
    float MAX_SOUND_VOLUME = 100.0F;
    float MAX_SOUND_PITCH = 2.0F;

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

    /** Compiled per-click-action and {@code all} action lists attached to an icon or slot rule. */
    @ThreadSafe
    final class Script {

        public static final Script EMPTY = new Script(new EnumMap<>(MenuClick.Action.class), List.of());

        private final EnumMap<MenuClick.Action, List<ViewAction>> byClick;
        private final List<ViewAction> all;

        private Script(EnumMap<MenuClick.Action, List<ViewAction>> byClick, List<ViewAction> all) {
            this.byClick = byClick;
            this.all = List.copyOf(all);
        }

        public static Script ofAll(List<ViewAction> actions) {
            Objects.requireNonNull(actions, "actions");
            return actions.isEmpty() ? EMPTY : new Script(new EnumMap<>(MenuClick.Action.class), actions);
        }

        public static Script ofTriggers(Map<ClickTrigger, List<ViewAction>> triggers) {
            Objects.requireNonNull(triggers, "triggers");
            if (triggers.isEmpty()) return EMPTY;
            EnumMap<MenuClick.Action, List<ViewAction>> map = new EnumMap<>(MenuClick.Action.class);
            List<ViewAction> allList = List.of();
            for (var entry : triggers.entrySet()) {
                List<ViewAction> acts = List.copyOf(entry.getValue());
                if (acts.isEmpty()) continue;
                MenuClick.Action click = entry.getKey().toClickAction();
                if (click == null) allList = acts;
                else map.put(click, acts);
            }
            return (map.isEmpty() && allList.isEmpty()) ? EMPTY : new Script(map, allList);
        }

        public boolean isEmpty() { return byClick.isEmpty() && all.isEmpty(); }
        public List<ViewAction> all() { return all; }

        /** Returns the ordered action list for {@code action}: click-specific actions followed by {@code all}. */
        public List<ViewAction> resolve(MenuClick.Action action) {
            List<ViewAction> specific = byClick.get(Objects.requireNonNull(action, "action"));
            if (specific == null || specific.isEmpty()) return all;
            if (all.isEmpty()) return specific;
            List<ViewAction> combined = new ArrayList<>(specific.size() + all.size());
            combined.addAll(specific);
            combined.addAll(all);
            return combined;
        }

        public List<ViewAction> flattenAllActions() {
            List<ViewAction> out = new ArrayList<>(all);
            for (List<ViewAction> list : byClick.values()) out.addAll(list);
            return out;
        }
    }

    record PlayerCmd(CompiledRichText command) implements ViewAction {
        public PlayerCmd { Objects.requireNonNull(command, "command"); }
    }

    record ConsoleCmd(CompiledRichText command) implements ViewAction {
        public ConsoleCmd { Objects.requireNonNull(command, "command"); }
    }

    record OpenView(
            boolean silent,
            CompiledRichText targetId,
            @Nullable CompiledRichText layoutId,
            Map<String, CompiledRichText> args
    ) implements ViewAction {
        public OpenView {
            Objects.requireNonNull(targetId, "targetId");
            args = Map.copyOf(Objects.requireNonNull(args, "args"));
        }
    }

    record Page(@Nullable String sourceId, PageOp op, @Nullable CompiledRichText pageExpr) implements ViewAction {
        public Page { Objects.requireNonNull(op, "op"); }
    }

    record Scroll(@Nullable String sourceId, ScrollOp op, @Nullable CompiledRichText stepExpr) implements ViewAction {
        public Scroll { Objects.requireNonNull(op, "op"); }
    }

    record SwitchLayout(CompiledRichText layoutId) implements ViewAction {
        public SwitchLayout { Objects.requireNonNull(layoutId, "layoutId"); }
    }

    record Filter(
            @Nullable String sourceId,
            FilterOp op,
            @Nullable CompiledRichText key,
            @Nullable CompiledRichText value
    ) implements ViewAction {
        public Filter { Objects.requireNonNull(op, "op"); }
    }

    record Refresh(char[] symbols) implements ViewAction {
        public static final Refresh FULL = new Refresh(new char[0]);
        public Refresh { symbols = Objects.requireNonNull(symbols, "symbols").clone(); }
        public boolean isFull() { return symbols.length == 0; }

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof Refresh o && Arrays.equals(symbols, o.symbols);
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

    record Back(boolean silent) implements ViewAction {}

    record Close(boolean silent) implements ViewAction {}

    record Prompt(
            String varKey,
            CompiledRichText title,
            CompiledRichText label,
            CompiledRichText initial,
            int maxLength
    ) implements ViewAction {
        public Prompt {
            Objects.requireNonNull(varKey, "varKey");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(initial, "initial");
            maxLength = Math.max(1, Math.min(MAX_PROMPT_LENGTH, maxLength));
        }
    }

    record Confirm(
            CompiledRichText title,
            CompiledRichText body,
            CompiledRichText confirmLabel,
            CompiledRichText cancelLabel
    ) implements ViewAction {
        public Confirm {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(confirmLabel, "confirmLabel");
            Objects.requireNonNull(cancelLabel, "cancelLabel");
        }
    }

    record Arm(long windowMillis) implements ViewAction {}

    record SetVar(String key, CompiledRichText value, @Nullable ViewMathExpr mathExpr) implements ViewAction {
        public SetVar {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }

        public SetVar(String key, CompiledRichText value) {
            this(key, value, null);
        }
    }

    record ToggleVar(String key) implements ViewAction {
        public ToggleVar { Objects.requireNonNull(key, "key"); }
    }

    record IncVar(String key, double delta, boolean integerStep, double min, double max) implements ViewAction {
        public IncVar { Objects.requireNonNull(key, "key"); }
    }

    record Delay(long ticks) implements ViewAction {}

    record Return() implements ViewAction {
        public static final Return INSTANCE = new Return();
    }

    record Message(CompiledRichText text) implements ViewAction {
        public Message { Objects.requireNonNull(text, "text"); }
    }

    record ActionBar(CompiledRichText text) implements ViewAction {
        public ActionBar { Objects.requireNonNull(text, "text"); }
    }

    record Title(
            CompiledRichText title,
            CompiledRichText subtitle,
            int fadeInTicks,
            int stayTicks,
            int fadeOutTicks
    ) implements ViewAction {
        public Title {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(subtitle, "subtitle");
        }
    }

    record Sound(
            CompiledRichText keyExpr,
            @Nullable Key staticKey,
            CompiledRichText volumeExpr,
            float staticVolume,
            CompiledRichText pitchExpr,
            float staticPitch
    ) implements ViewAction {
        public Sound {
            Objects.requireNonNull(keyExpr, "keyExpr");
            Objects.requireNonNull(volumeExpr, "volumeExpr");
            Objects.requireNonNull(pitchExpr, "pitchExpr");
        }
    }

    record Branch(ViewCondition condition, List<ViewAction> actions, List<ViewAction> deny) implements ViewAction {
        public Branch {
            Objects.requireNonNull(condition, "condition");
            actions = List.copyOf(Objects.requireNonNull(actions, "actions"));
            deny = List.copyOf(Objects.requireNonNull(deny, "deny"));
        }
    }
}
