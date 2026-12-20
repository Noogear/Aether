package com.aether.engine.ui;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Thin factories over Paper 26.3's native {@link Dialog} API and Adventure 5.2's {@link Audience#showDialog}.
 * Replaces custom packet/YAML dialog frameworks with vanilla client forms and built-in click callbacks.
 */
public final class QuickDialogs {

    private static final Duration DEFAULT_LIFETIME = Duration.ofSeconds(60);

    private QuickDialogs() {}

    /** Builds a native confirmation dialog invoking {@code onConfirm} at most once within 60 seconds. */
    public static Dialog confirm(
            Component title,
            List<Component> bodyLines,
            Component confirmLabel,
            Component cancelLabel,
            Consumer<Audience> onConfirm
    ) {
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(bodyLines, "bodyLines");
        Objects.requireNonNull(confirmLabel, "confirmLabel");
        Objects.requireNonNull(cancelLabel, "cancelLabel");
        Objects.requireNonNull(onConfirm, "onConfirm");

        ClickCallback.Options singleUse = ClickCallback.Options.builder()
                .uses(1)
                .lifetime(DEFAULT_LIFETIME)
                .build();
        ActionButton yes = ActionButton.builder(confirmLabel)
                .action(DialogAction.customClick((view, audience) -> onConfirm.accept(audience), singleUse))
                .build();
        ActionButton no = ActionButton.builder(cancelLabel).build();

        return Dialog.create(factory -> factory.empty()
                .base(DialogBase.builder(title)
                        .body(toPlainBodies(bodyLines))
                        .canCloseWithEscape(true)
                        .build())
                .type(DialogType.confirmation(yes, no)));
    }

    /** Builds a native notice dialog with a single dismiss button. */
    public static Dialog notice(Component title, List<Component> bodyLines, Component okLabel) {
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(bodyLines, "bodyLines");
        Objects.requireNonNull(okLabel, "okLabel");
        ActionButton ok = ActionButton.builder(okLabel).build();
        return Dialog.create(factory -> factory.empty()
                .base(DialogBase.builder(title)
                        .body(toPlainBodies(bodyLines))
                        .canCloseWithEscape(true)
                        .build())
                .type(DialogType.notice(ok)));
    }

    /** Convenience helper showing a confirmation dialog directly via Adventure {@link Audience#showDialog}. */
    public static void showConfirm(
            Audience audience,
            Component title,
            List<Component> bodyLines,
            Component confirmLabel,
            Component cancelLabel,
            Consumer<Audience> onConfirm
    ) {
        audience.showDialog(confirm(title, bodyLines, confirmLabel, cancelLabel, onConfirm));
    }

    private static List<DialogBody> toPlainBodies(List<Component> lines) {
        List<DialogBody> bodies = new ArrayList<>(lines.size());
        for (int i = 0, n = lines.size(); i < n; i++) {
            bodies.add(DialogBody.plainMessage(lines.get(i)));
        }
        return bodies;
    }
}
