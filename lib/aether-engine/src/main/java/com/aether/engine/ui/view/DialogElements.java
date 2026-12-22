package com.aether.engine.ui.view;

import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.CompiledRichText;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Immutable native MC 26.3 / Paper 26.3 Dialog element IR models (bodies, inputs, buttons, and
 * dialog references) compiled from unified base-plus-conditional-override YAML definitions.
 */
public final class DialogElements {

    private DialogElements() {}

    public enum RefKind { DIALOG, REGISTRY, TAG }

    public enum NativeActionKind { URL, COPY, SUGGEST, SHOW_DIALOG, COMMAND_TEMPLATE }

    public record DialogRef(RefKind kind, String id) {
        public DialogRef {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(id, "id");
        }
    }

    /** Sealed native MC 26.3 {@code DialogBody} display payloads ({@code plain_message} and {@code item}). */
    public sealed interface BodyDisplay permits PlainMessageDisplay, ItemBodyDisplay {}

    public record PlainMessageDisplay(List<CompiledRichText> contents, int width) implements BodyDisplay {
        public PlainMessageDisplay {
            contents = List.copyOf(Objects.requireNonNull(contents, "contents"));
        }
    }

    public record ItemBodyDisplay(
            ItemSpec item,
            @Nullable PlainMessageDisplay description,
            boolean showDecorations,
            boolean showTooltip,
            int width,
            int height
    ) implements BodyDisplay {
        public ItemBodyDisplay {
            Objects.requireNonNull(item, "item");
        }
    }

    public record BodyBranch(MenuCondition condition, BodyDisplay display) {
        public BodyBranch {
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(display, "display");
        }
    }

    public record BodyRule(String id, @Nullable String sourceId, int perPage, List<BodyBranch> branches) {
        public BodyRule {
            Objects.requireNonNull(id, "id");
            perPage = Math.max(1, perPage);
            branches = List.copyOf(Objects.requireNonNull(branches, "branches"));
        }
    }

    /** Sealed native MC 26.3 {@code DialogInput} display payloads. */
    public sealed interface InputDisplay permits
            TextInputDisplay, BooleanInputDisplay, NumberRangeInputDisplay, SingleOptionInputDisplay {}

    public record MultilineSpec(@Nullable Integer maxLines, @Nullable Integer height) {}

    public record TextInputDisplay(
            CompiledRichText label,
            int width,
            boolean labelVisible,
            CompiledRichText initial,
            int maxLength,
            @Nullable MultilineSpec multiline
    ) implements InputDisplay {
        public TextInputDisplay {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(initial, "initial");
        }
    }

    public record BooleanInputDisplay(
            CompiledRichText label,
            CompiledRichText initial,
            String onTrue,
            String onFalse
    ) implements InputDisplay {
        public BooleanInputDisplay {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(initial, "initial");
            Objects.requireNonNull(onTrue, "onTrue");
            Objects.requireNonNull(onFalse, "onFalse");
        }
    }

    public record NumberRangeInputDisplay(
            CompiledRichText label,
            CompiledRichText start,
            CompiledRichText end,
            int width,
            String labelFormat,
            @Nullable CompiledRichText initial,
            @Nullable CompiledRichText step
    ) implements InputDisplay {
        public NumberRangeInputDisplay {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(start, "start");
            Objects.requireNonNull(end, "end");
            Objects.requireNonNull(labelFormat, "labelFormat");
        }
    }

    public record OptionSpec(String id, @Nullable CompiledRichText display, boolean initial) {
        public OptionSpec {
            Objects.requireNonNull(id, "id");
        }
    }

    public record SingleOptionInputDisplay(
            CompiledRichText label,
            List<OptionSpec> options,
            int width,
            boolean labelVisible
    ) implements InputDisplay {
        public SingleOptionInputDisplay {
            Objects.requireNonNull(label, "label");
            options = List.copyOf(Objects.requireNonNull(options, "options"));
        }
    }

    public record InputBranch(MenuCondition condition, InputDisplay display) {
        public InputBranch {
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(display, "display");
        }
    }

    public record InputRule(String key, @Nullable String sourceId, List<InputBranch> branches) {
        public InputRule {
            Objects.requireNonNull(key, "key");
            branches = List.copyOf(Objects.requireNonNull(branches, "branches"));
        }
    }

    /** Native MC 26.3 {@code ActionButton} display attributes ({@code label}, {@code tooltip}, {@code width}). */
    public record ButtonDisplay(CompiledRichText label, List<CompiledRichText> tooltip, int width) {
        public ButtonDisplay {
            Objects.requireNonNull(label, "label");
            tooltip = List.copyOf(Objects.requireNonNull(tooltip, "tooltip"));
        }
    }

    /** Button interaction payload: either server-side {@link MenuAction} list or client-native static/template action. */
    public sealed interface ButtonAction permits ServerActions, NativeAction {
        boolean isEmpty();
    }

    public record ServerActions(List<MenuAction> actions) implements ButtonAction {
        public static final ServerActions EMPTY = new ServerActions(List.of());

        public ServerActions {
            actions = List.copyOf(Objects.requireNonNull(actions, "actions"));
        }

        @Override public boolean isEmpty() { return actions.isEmpty(); }
    }

    public record NativeAction(NativeActionKind kind, CompiledRichText value) implements ButtonAction {
        public NativeAction {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(value, "value");
        }

        @Override public boolean isEmpty() { return false; }
    }

    public record ButtonBranch(
            MenuCondition condition,
            ButtonDisplay display,
            ButtonAction action,
            boolean explicitActions
    ) {
        public ButtonBranch {
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(display, "display");
            Objects.requireNonNull(action, "action");
        }
    }

    public record ButtonRule(
            String id,
            @Nullable String sourceId,
            int perPage,
            List<ButtonBranch> branches,
            ButtonAction fallbackAction
    ) {
        public ButtonRule {
            Objects.requireNonNull(id, "id");
            perPage = Math.max(1, perPage);
            branches = List.copyOf(Objects.requireNonNull(branches, "branches"));
            Objects.requireNonNull(fallbackAction, "fallbackAction");
        }

        public boolean isDataSource() { return sourceId != null; }
    }
}
