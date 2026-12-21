package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.menu.MenuClick;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pre-compiled declarative menu action AST covering 21 atomic actions across 5 orthogonal
 * categories plus structured {@link Branch} conditional reaction blocks.
 */
@ThreadSafe
public sealed interface MenuAction permits
        MenuAction.PlayerCmd,
        MenuAction.ConsoleCmd,
        MenuAction.OpenMenu,
        MenuAction.Page,
        MenuAction.SwitchLayout,
        MenuAction.Filter,
        MenuAction.Refresh,
        MenuAction.Back,
        MenuAction.Close,
        MenuAction.Prompt,
        MenuAction.Confirm,
        MenuAction.Arm,
        MenuAction.SetVar,
        MenuAction.ToggleVar,
        MenuAction.IncVar,
        MenuAction.Delay,
        MenuAction.Return,
        MenuAction.Message,
        MenuAction.ActionBar,
        MenuAction.Title,
        MenuAction.Sound,
        MenuAction.Branch {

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

        private final EnumMap<MenuClick.Action, List<MenuAction>> byClick;
        private final List<MenuAction> all;

        private Script(EnumMap<MenuClick.Action, List<MenuAction>> byClick, List<MenuAction> all) {
            this.byClick = byClick;
            this.all = List.copyOf(all);
        }

        public static Script ofAll(List<MenuAction> actions) {
            Objects.requireNonNull(actions, "actions");
            return actions.isEmpty() ? EMPTY : new Script(new EnumMap<>(MenuClick.Action.class), actions);
        }

        public static Script ofTriggers(Map<ClickTrigger, List<MenuAction>> triggers) {
            Objects.requireNonNull(triggers, "triggers");
            if (triggers.isEmpty()) return EMPTY;
            EnumMap<MenuClick.Action, List<MenuAction>> map = new EnumMap<>(MenuClick.Action.class);
            List<MenuAction> allList = List.of();
            for (var entry : triggers.entrySet()) {
                List<MenuAction> acts = List.copyOf(entry.getValue());
                if (acts.isEmpty()) continue;
                MenuClick.Action click = entry.getKey().toClickAction();
                if (click == null) allList = acts;
                else map.put(click, acts);
            }
            return (map.isEmpty() && allList.isEmpty()) ? EMPTY : new Script(map, allList);
        }

        public boolean isEmpty() { return byClick.isEmpty() && all.isEmpty(); }
        public List<MenuAction> all() { return all; }

        /** Returns the ordered action list for {@code action}: click-specific actions followed by {@code all}. */
        public List<MenuAction> resolve(MenuClick.Action action) {
            List<MenuAction> specific = byClick.get(Objects.requireNonNull(action, "action"));
            if (specific == null || specific.isEmpty()) return all;
            if (all.isEmpty()) return specific;
            List<MenuAction> combined = new ArrayList<>(specific.size() + all.size());
            combined.addAll(specific);
            combined.addAll(all);
            return combined;
        }

        List<MenuAction> flattenAllActions() {
            List<MenuAction> out = new ArrayList<>(all);
            for (List<MenuAction> list : byClick.values()) out.addAll(list);
            return out;
        }
    }

    record PlayerCmd(CompiledRichText command) implements MenuAction {
        public PlayerCmd { Objects.requireNonNull(command, "command"); }
    }

    record ConsoleCmd(CompiledRichText command) implements MenuAction {
        public ConsoleCmd { Objects.requireNonNull(command, "command"); }
    }

    record OpenMenu(
            boolean silent,
            CompiledRichText targetId,
            @Nullable CompiledRichText layoutId,
            Map<String, CompiledRichText> args
    ) implements MenuAction {
        public OpenMenu {
            Objects.requireNonNull(targetId, "targetId");
            args = Map.copyOf(Objects.requireNonNull(args, "args"));
        }
    }

    record Page(@Nullable String sourceId, PageOp op, @Nullable CompiledRichText pageExpr) implements MenuAction {
        public Page { Objects.requireNonNull(op, "op"); }
    }

    record SwitchLayout(CompiledRichText layoutId) implements MenuAction {
        public SwitchLayout { Objects.requireNonNull(layoutId, "layoutId"); }
    }

    record Filter(
            @Nullable String sourceId,
            FilterOp op,
            @Nullable CompiledRichText key,
            @Nullable CompiledRichText value
    ) implements MenuAction {
        public Filter { Objects.requireNonNull(op, "op"); }
    }

    record Refresh(char[] symbols) implements MenuAction {
        public static final Refresh FULL = new Refresh(new char[0]);
        public Refresh { symbols = Objects.requireNonNull(symbols, "symbols").clone(); }
        public boolean isFull() { return symbols.length == 0; }
    }

    record Back(boolean silent) implements MenuAction {}

    record Close(boolean silent) implements MenuAction {}

    record Prompt(
            String varKey,
            CompiledRichText title,
            CompiledRichText label,
            CompiledRichText initial,
            int maxLength
    ) implements MenuAction {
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
    ) implements MenuAction {
        public Confirm {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(confirmLabel, "confirmLabel");
            Objects.requireNonNull(cancelLabel, "cancelLabel");
        }
    }

    record Arm(long windowMillis) implements MenuAction {}

    record SetVar(String key, CompiledRichText value) implements MenuAction {
        public SetVar { Objects.requireNonNull(key, "key"); Objects.requireNonNull(value, "value"); }
    }

    record ToggleVar(String key) implements MenuAction {
        public ToggleVar { Objects.requireNonNull(key, "key"); }
    }

    record IncVar(String key, double delta, boolean integerStep, double min, double max) implements MenuAction {
        public IncVar { Objects.requireNonNull(key, "key"); }
    }

    record Delay(long ticks) implements MenuAction {}

    record Return() implements MenuAction {
        public static final Return INSTANCE = new Return();
    }

    record Message(CompiledRichText text) implements MenuAction {
        public Message { Objects.requireNonNull(text, "text"); }
    }

    record ActionBar(CompiledRichText text) implements MenuAction {
        public ActionBar { Objects.requireNonNull(text, "text"); }
    }

    record Title(
            CompiledRichText title,
            CompiledRichText subtitle,
            int fadeInTicks,
            int stayTicks,
            int fadeOutTicks
    ) implements MenuAction {
        public Title { Objects.requireNonNull(title, "title"); Objects.requireNonNull(subtitle, "subtitle"); }
    }

    record Sound(
            CompiledRichText keyExpr,
            @Nullable Key staticKey,
            CompiledRichText volumeExpr,
            float staticVolume,
            CompiledRichText pitchExpr,
            float staticPitch
    ) implements MenuAction {
        public Sound {
            Objects.requireNonNull(keyExpr, "keyExpr");
            Objects.requireNonNull(volumeExpr, "volumeExpr");
            Objects.requireNonNull(pitchExpr, "pitchExpr");
        }
    }

    record Branch(MenuCondition condition, List<MenuAction> actions, List<MenuAction> deny) implements MenuAction {
        public Branch {
            Objects.requireNonNull(condition, "condition");
            actions = List.copyOf(Objects.requireNonNull(actions, "actions"));
            deny = List.copyOf(Objects.requireNonNull(deny, "deny"));
        }
    }
}
