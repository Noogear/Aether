package com.aether.engine.ui.view.dialog;

import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;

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

    /** Target resolution kind for a {@link DialogRef}. */
    public enum RefKind { DIALOG, REGISTRY, TAG }

    /** Native client-side action kind supported by MC 26.3 dialog buttons. */
    public enum NativeActionKind { URL, COPY, SUGGEST, SHOW_DIALOG, COMMAND_TEMPLATE }

    /** Reference pointing to a catalog dialog, Paper registry entry, or dialog tag. */
    public record DialogRef(RefKind kind, String id) {
        public DialogRef {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(id, "id");
        }
    }

    /** Sealed native MC 26.3 {@code DialogBody} display payloads ({@code plain_message} and {@code item}). */
    public sealed interface BodyDisplay permits PlainMessageDisplay, ItemBodyDisplay {}

    /** Plain text message body element with line templates and maximum wrap width. */
    public record PlainMessageDisplay(List<CompiledRichText> contents, int width) implements BodyDisplay {
        public PlainMessageDisplay {
            contents = List.copyOf(Objects.requireNonNull(contents, "contents"));
        }
    }

    /** Item preview body element with optional description, decorations, and tooltip toggle. */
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

    /** Conditional branch pairing a {@link ConditionExpr} with a {@link BodyDisplay}. */
    public record BodyBranch(ConditionExpr condition, BodyDisplay display) {
        public BodyBranch {
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(display, "display");
        }
    }

    /** Compiled body slot rule supporting static or data-source-backed conditional branches. */
    public record BodyRule(String id, @Nullable String sourceId, int perPage, int scrollStep, List<BodyBranch> branches) {
        public BodyRule {
            Objects.requireNonNull(id, "id");
            if (perPage < 1) throw new IllegalArgumentException("BodyRule perPage must be >= 1: " + perPage);
            if (scrollStep < 1) throw new IllegalArgumentException("BodyRule scrollStep must be >= 1: " + scrollStep);
            branches = List.copyOf(Objects.requireNonNull(branches, "branches"));
        }
    }

    /** Sealed native MC 26.3 {@code DialogInput} display payloads. */
    public sealed interface InputDisplay permits
            TextInputDisplay, BooleanInputDisplay, NumberRangeInputDisplay, SingleOptionInputDisplay {}

    /** Optional multiline configuration for a {@link TextInputDisplay}. */
    public record MultilineSpec(@Nullable Integer maxLines, @Nullable Integer height) {}

    /** Native MC 26.3 text input element specification. */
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

    /** Native MC 26.3 boolean toggle input element specification. */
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

    /** Native MC 26.3 numeric slider range input element specification. */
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

    /** Single selectable option entry within a {@link SingleOptionInputDisplay}. */
    public record OptionSpec(String id, @Nullable CompiledRichText display, boolean initial) {
        public OptionSpec {
            Objects.requireNonNull(id, "id");
        }
    }

    /** Native MC 26.3 single-option selector input element specification. */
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

    /** Conditional branch pairing a {@link ConditionExpr} with an {@link InputDisplay}. */
    public record InputBranch(ConditionExpr condition, InputDisplay display) {
        public InputBranch {
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(display, "display");
        }
    }

    /** Compiled input control rule with conditional display overrides. */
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

    /** Button interaction payload: either server-side {@link ActionProgram} or client-native static/template action. */
    public sealed interface ButtonAction permits ServerActions, NativeAction {
        boolean isEmpty();
    }

    /** Server-side {@link ActionProgram} executed when a dialog button is clicked. */
    public record ServerActions(ActionProgram program) implements ButtonAction {
        public static final ServerActions EMPTY = new ServerActions(ActionProgram.EMPTY);

        public ServerActions {
            Objects.requireNonNull(program, "program");
        }

        @Override public boolean isEmpty() { return program.isEmpty(); }
    }

    /** Client-native dialog button action (URL, clipboard copy, chat suggestion, or command template). */
    public record NativeAction(NativeActionKind kind, CompiledRichText value) implements ButtonAction {
        public NativeAction {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(value, "value");
        }

        @Override public boolean isEmpty() { return false; }
    }

    /** Conditional branch pairing a {@link ConditionExpr} with button appearance and click action. */
    public record ButtonBranch(
            ConditionExpr condition,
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

    /** Compiled dialog button rule supporting static or data-source-backed buttons. */
    public record ButtonRule(
            String id,
            @Nullable String sourceId,
            int perPage,
            int scrollStep,
            List<ButtonBranch> branches,
            ButtonAction fallbackAction
    ) {
        public ButtonRule {
            Objects.requireNonNull(id, "id");
            if (perPage < 1) throw new IllegalArgumentException("ButtonRule perPage must be >= 1: " + perPage);
            if (scrollStep < 1) throw new IllegalArgumentException("ButtonRule scrollStep must be >= 1: " + scrollStep);
            branches = List.copyOf(Objects.requireNonNull(branches, "branches"));
            Objects.requireNonNull(fallbackAction, "fallbackAction");
        }

        public boolean isDataSource() { return sourceId != null; }
    }
}
