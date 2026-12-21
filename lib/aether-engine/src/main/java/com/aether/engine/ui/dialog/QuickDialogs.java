package com.aether.engine.ui.dialog;

import io.papermc.paper.dialog.Dialog;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Symmetric factory shortcuts over {@link FormDialog} and Paper 26.3's native {@link Dialog} API
 * (display via {@link Audience#showDialog(Dialog)}). Interactive factories ({@link #confirm},
 * {@link #textPrompt}, {@link #numberPrompt}, {@link #multiAction}) build per-viewer single-use
 * dialogs with double-submit protection; {@link #notice} has no action callback and is reusable.
 */
public final class QuickDialogs {

    public record QuickAction(Component label, @Nullable Component tooltip, Consumer<Audience> onClick) {
        public QuickAction {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(onClick, "onClick");
        }

        public static QuickAction of(Component label, Consumer<Audience> onClick) {
            return new QuickAction(label, null, onClick);
        }
    }

    private QuickDialogs() {}

    public static Dialog confirm(
            Component title, List<Component> bodyLines,
            Component confirmLabel, Component cancelLabel, Consumer<Audience> onConfirm
    ) {
        Objects.requireNonNull(onConfirm, "onConfirm");
        return FormDialog.builder(title)
                .bodyLines(bodyLines)
                .submitButton(confirmLabel, (audience, ignored) -> onConfirm.accept(audience))
                .cancelButton(cancelLabel)
                .build();
    }

    public static Dialog notice(Component title, List<Component> bodyLines, Component okLabel) {
        return FormDialog.builder(title)
                .bodyLines(bodyLines)
                .cancelButton(okLabel)
                .build();
    }

    public static Dialog textPrompt(
            Component title, Component inputLabel, String initial, int maxLength,
            Component confirmLabel, Component cancelLabel, BiConsumer<Audience, String> onSubmit
    ) {
        Objects.requireNonNull(onSubmit, "onSubmit");
        return FormDialog.builder(title)
                .text("value", inputLabel, initial, maxLength)
                .submitButton(confirmLabel, (aud, resp) -> onSubmit.accept(aud, resp.trimmedText("value")))
                .cancelButton(cancelLabel)
                .build();
    }

    public static Dialog numberPrompt(
            Component title, Component inputLabel, float min, float max, float step, float initial,
            Component confirmLabel, Component cancelLabel, BiConsumer<Audience, Float> onSubmit
    ) {
        Objects.requireNonNull(onSubmit, "onSubmit");
        return FormDialog.builder(title)
                .slider("value", inputLabel, min, max, step, initial)
                .submitButton(confirmLabel, (aud, resp) -> onSubmit.accept(aud, resp.number("value", initial)))
                .cancelButton(cancelLabel)
                .build();
    }

    public static Dialog multiAction(
            Component title, List<Component> bodyLines, int columns,
            List<QuickAction> actions, @Nullable Component cancelLabel
    ) {
        Objects.requireNonNull(actions, "actions");
        FormDialog builder = FormDialog.builder(title).bodyLines(bodyLines).columns(columns);
        for (int i = 0, n = actions.size(); i < n; i++) {
            QuickAction action = actions.get(i);
            builder.actionButton(action.label(), action.tooltip(), 0, (aud, ignored) -> action.onClick().accept(aud));
        }
        if (cancelLabel != null) builder.cancelButton(cancelLabel);
        return builder.build();
    }
}
