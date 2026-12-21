package com.aether.engine.ui.dialog;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput;
import io.papermc.paper.registry.data.dialog.input.TextDialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Fluent Paper 26.3 native {@link Dialog} form builder supporting text inputs, numeric range sliders,
 * boolean toggles, single-option selectors, item previews, multi-column action grids, and shared
 * single-use double-submit protection — replacing legacy anvil/chat input hacks with zero NMS leakage.
 */
public final class FormDialog {

    private static final Duration DEFAULT_LIFETIME = Duration.ofMinutes(2);

    public record Option(String id, Component label, boolean selected) {
        public Option {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(label, "label");
            if (id.isBlank()) throw new IllegalArgumentException("Option id cannot be blank");
        }

        public static Option of(String id, Component label) { return new Option(id, label, false); }
        public static Option selected(String id, Component label) { return new Option(id, label, true); }
    }

    private record PendingAction(
            Component label, @Nullable Component tooltip, int width, BiConsumer<Audience, FormResponse> handler
    ) {}

    private final Component title;
    private final List<DialogBody> bodies = new ArrayList<>();
    private final List<DialogInput> inputs = new ArrayList<>();
    private final List<PendingAction> actions = new ArrayList<>();
    private @Nullable Component externalTitle;
    private @Nullable Component cancelLabel;
    private @Nullable Consumer<Audience> cancelHandler;
    private DialogBase.DialogAfterAction afterAction = DialogBase.DialogAfterAction.CLOSE;
    private boolean canCloseWithEscape = true;
    private boolean singleUse = true;
    private Duration callbackLifetime = DEFAULT_LIFETIME;
    private int columns = 2;

    private FormDialog(Component title) { this.title = Objects.requireNonNull(title, "title"); }

    public static FormDialog builder(Component title) { return new FormDialog(title); }

    /** Builds a single-use confirmation {@link Dialog} (display via {@link Audience#showDialog(Dialog)}). */
    public static Dialog confirm(
            Component title, List<Component> bodyLines,
            Component confirmLabel, Component cancelLabel, Consumer<Audience> onConfirm
    ) {
        Objects.requireNonNull(onConfirm, "onConfirm");
        return builder(title)
                .bodyLines(bodyLines)
                .submitButton(confirmLabel, (audience, ignored) -> onConfirm.accept(audience))
                .cancelButton(cancelLabel)
                .build();
    }

    /** Builds a reusable notice {@link Dialog} with no action callback. */
    public static Dialog notice(Component title, List<Component> bodyLines, Component okLabel) {
        return builder(title).bodyLines(bodyLines).cancelButton(okLabel).build();
    }

    /** Builds a single-use single-line text prompt {@link Dialog}. */
    public static Dialog textPrompt(
            Component title, Component inputLabel, String initial, int maxLength,
            Component confirmLabel, Component cancelLabel, BiConsumer<Audience, String> onSubmit
    ) {
        Objects.requireNonNull(onSubmit, "onSubmit");
        return builder(title)
                .text("value", inputLabel, initial, maxLength)
                .submitButton(confirmLabel, (aud, resp) -> onSubmit.accept(aud, resp.trimmedText("value")))
                .cancelButton(cancelLabel)
                .build();
    }

    public FormDialog body(Component line) {
        bodies.add(DialogBody.plainMessage(Objects.requireNonNull(line, "line")));
        return this;
    }

    public FormDialog bodyLines(List<? extends Component> lines) {
        Objects.requireNonNull(lines, "lines");
        for (int i = 0, n = lines.size(); i < n; i++) bodies.add(DialogBody.plainMessage(lines.get(i)));
        return this;
    }

    public FormDialog itemPreview(ItemStack item, @Nullable Component description) {
        Objects.requireNonNull(item, "item");
        var builder = DialogBody.item(item).showDecorations(true).showTooltip(true);
        if (description != null) builder.description(DialogBody.plainMessage(description));
        bodies.add(builder.build());
        return this;
    }

    public FormDialog text(String key, Component label, String initial, int maxLength) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(label, "label");
        inputs.add(DialogInput.text(key, label)
                .initial(Objects.requireNonNull(initial, "initial"))
                .maxLength(Math.max(1, maxLength))
                .build());
        return this;
    }

    public FormDialog multilineText(
            String key, Component label, String initial, int maxLength, int maxLines, int height
    ) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(label, "label");
        inputs.add(DialogInput.text(key, label)
                .initial(Objects.requireNonNull(initial, "initial"))
                .maxLength(Math.max(1, maxLength))
                .multiline(TextDialogInput.MultilineOptions.create(Math.max(1, maxLines), Math.max(20, height)))
                .build());
        return this;
    }

    public FormDialog slider(String key, Component label, float min, float max, float step, float initial) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(label, "label");
        if (max <= min) throw new IllegalArgumentException("Slider max (" + max + ") must exceed min (" + min + ")");
        var builder = DialogInput.numberRange(key, label, min, max).initial(Math.max(min, Math.min(max, initial)));
        if (step > 0.0F) builder.step(step);
        inputs.add(builder.build());
        return this;
    }

    public FormDialog toggle(String key, Component label, boolean initial) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(label, "label");
        inputs.add(DialogInput.bool(key, label).initial(initial).build());
        return this;
    }

    public FormDialog choice(String key, Component label, List<Option> options) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(options, "options");
        if (options.isEmpty()) throw new IllegalArgumentException("Choice input '" + key + "' requires at least one option");
        List<SingleOptionDialogInput.OptionEntry> entries = new ArrayList<>(options.size());
        for (int i = 0, n = options.size(); i < n; i++) {
            Option opt = options.get(i);
            entries.add(SingleOptionDialogInput.OptionEntry.create(opt.id(), opt.label(), opt.selected()));
        }
        inputs.add(DialogInput.singleOption(key, label, entries).build());
        return this;
    }

    public FormDialog externalTitle(@Nullable Component externalTitle) { this.externalTitle = externalTitle; return this; }
    public FormDialog afterAction(DialogBase.DialogAfterAction afterAction) {
        this.afterAction = Objects.requireNonNull(afterAction, "afterAction");
        return this;
    }
    public FormDialog canCloseWithEscape(boolean allowed) { this.canCloseWithEscape = allowed; return this; }
    public FormDialog singleUse(boolean singleUse) { this.singleUse = singleUse; return this; }

    public FormDialog callbackLifetime(Duration lifetime) {
        Objects.requireNonNull(lifetime, "lifetime");
        if (lifetime.isNegative() || lifetime.isZero()) {
            throw new IllegalArgumentException("callbackLifetime must be positive: " + lifetime);
        }
        this.callbackLifetime = lifetime;
        return this;
    }

    public FormDialog columns(int columns) {
        if (columns < 1 || columns > 4) throw new IllegalArgumentException("columns must be 1..4: " + columns);
        this.columns = columns;
        return this;
    }

    public FormDialog submitButton(Component label, BiConsumer<Audience, FormResponse> onSubmit) {
        return actionButton(label, null, 0, onSubmit);
    }

    public FormDialog actionButton(
            Component label, @Nullable Component tooltip, int width, BiConsumer<Audience, FormResponse> onClick
    ) {
        actions.add(new PendingAction(
                Objects.requireNonNull(label, "label"), tooltip, width, Objects.requireNonNull(onClick, "onClick")
        ));
        return this;
    }

    public FormDialog cancelButton(Component label) { return cancelButton(label, null); }

    public FormDialog cancelButton(Component label, @Nullable Consumer<Audience> onCancel) {
        this.cancelLabel = Objects.requireNonNull(label, "label");
        this.cancelHandler = onCancel;
        return this;
    }

    public Dialog build() {
        ClickCallback.Options options = buildCallbackOptions();
        @Nullable AtomicBoolean sharedGate = singleUse ? new AtomicBoolean(false) : null;
        DialogBase.Builder baseBuilder = DialogBase.builder(title)
                .body(bodies)
                .inputs(inputs)
                .canCloseWithEscape(canCloseWithEscape)
                .afterAction(afterAction)
                .pause(false);
        if (externalTitle != null) baseBuilder.externalTitle(externalTitle);
        DialogBase base = baseBuilder.build();
        DialogType type = resolveDialogType(options, sharedGate);
        return Dialog.create(factory -> factory.empty().base(base).type(type));
    }

    private DialogType resolveDialogType(ClickCallback.Options options, @Nullable AtomicBoolean sharedGate) {
        if (actions.isEmpty()) {
            return DialogType.notice(buildCancelButton(options, sharedGate, cancelLabel != null ? cancelLabel : Component.text("OK")));
        }
        if (actions.size() == 1 && cancelLabel != null) {
            return DialogType.confirmation(
                    buildActionButton(actions.getFirst(), options, sharedGate),
                    buildCancelButton(options, sharedGate, cancelLabel)
            );
        }
        if (actions.size() == 1) return DialogType.notice(buildActionButton(actions.getFirst(), options, sharedGate));
        List<ActionButton> built = new ArrayList<>(actions.size());
        for (int i = 0, n = actions.size(); i < n; i++) built.add(buildActionButton(actions.get(i), options, sharedGate));
        var multi = DialogType.multiAction(built).columns(columns);
        if (cancelLabel != null) multi.exitAction(buildCancelButton(options, sharedGate, cancelLabel));
        return multi.build();
    }

    private ActionButton buildActionButton(
            PendingAction pending, ClickCallback.Options options, @Nullable AtomicBoolean sharedGate
    ) {
        var builder = ActionButton.builder(pending.label())
                .action(DialogAction.customClick((view, audience) -> {
                    if (sharedGate != null && !sharedGate.compareAndSet(false, true)) return;
                    pending.handler().accept(audience, new FormResponse(view));
                }, options));
        if (pending.tooltip() != null) builder.tooltip(pending.tooltip());
        if (pending.width() > 0) builder.width(pending.width());
        return builder.build();
    }

    private ActionButton buildCancelButton(
            ClickCallback.Options options, @Nullable AtomicBoolean sharedGate, Component label
    ) {
        var builder = ActionButton.builder(label);
        if (cancelHandler != null) {
            Consumer<Audience> handler = cancelHandler;
            builder.action(DialogAction.customClick((view, audience) -> {
                if (sharedGate != null && !sharedGate.compareAndSet(false, true)) return;
                handler.accept(audience);
            }, options));
        }
        return builder.build();
    }

    private ClickCallback.Options buildCallbackOptions() {
        var builder = ClickCallback.Options.builder().lifetime(callbackLifetime);
        if (singleUse) builder.uses(1);
        return builder.build();
    }
}
