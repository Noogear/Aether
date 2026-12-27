package com.aether.engine.ui.view.dialog;

import com.aether.engine.ui.view.dialog.DialogFrame.BodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.BooleanInputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.ButtonEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.InputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.ItemBodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.NativeClick;
import com.aether.engine.ui.view.dialog.DialogFrame.NumberRangeInputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.OptionEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.SingleOptionInputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.TextBodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.TextInputEntry;
import com.aether.engine.ui.view.dialog.DialogElements.DialogRef;
import com.aether.engine.ui.view.dialog.DialogElements.RefKind;
import com.aether.engine.ui.view.dialog.DialogTemplate.AfterAction;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput;
import io.papermc.paper.registry.data.dialog.input.TextDialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import io.papermc.paper.registry.keys.tags.DialogTagKeys;
import io.papermc.paper.registry.set.RegistrySet;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Package-private assembler converting a headless {@link DialogFrame} into a live native
 * Paper 26.3 {@link Dialog} with zero reflection and zero NMS usage.
 */
final class DialogPaperAssembler {

    private static final Logger LOGGER = LoggerFactory.getLogger(DialogPaperAssembler.class);

    private DialogPaperAssembler() {}

    static Dialog toPaperDialog(DialogFrame frame) {
        int uses = frame.afterAction() == AfterAction.NONE ? ClickCallback.UNLIMITED_USES : 1;
        ClickCallback.Options cbOpts = ClickCallback.Options.builder()
                .uses(uses)
                .lifetime(frame.callbackLifetime())
                .build();
        List<DialogBody> bodies = buildBodies(frame.bodies(), frame);
        List<DialogInput> inputs = buildInputs(frame.inputs());
        DialogBase.Builder base = DialogBase.builder(frame.title())
                .body(bodies)
                .inputs(inputs)
                .canCloseWithEscape(frame.canCloseWithEscape())
                .pause(frame.pause())
                .afterAction(toPaperAfter(frame.afterAction()));
        if (frame.externalTitle() != null) base.externalTitle(frame.externalTitle());
        DialogType type = buildType(frame, cbOpts);
        DialogBase builtBase = base.build();
        return Dialog.create(factory -> factory.empty().base(builtBase).type(type));
    }

    private static DialogBase.DialogAfterAction toPaperAfter(AfterAction after) {
        return switch (after) {
            case CLOSE -> DialogBase.DialogAfterAction.CLOSE;
            case NONE -> DialogBase.DialogAfterAction.NONE;
            case WAIT_FOR_RESPONSE -> DialogBase.DialogAfterAction.WAIT_FOR_RESPONSE;
        };
    }

    private static List<DialogBody> buildBodies(List<BodyEntry> entries, DialogFrame frame) {
        if (entries.isEmpty()) return List.of();
        List<DialogBody> out = new ArrayList<>(entries.size());
        for (int i = 0, n = entries.size(); i < n; i++) {
            BodyEntry e = entries.get(i);
            if (e instanceof TextBodyEntry t) {
                out.add(buildPlainBody(t, frame));
            } else if (e instanceof ItemBodyEntry item) {
                var builder = DialogBody.item(item.item())
                        .showDecorations(item.showDecorations())
                        .showTooltip(item.showTooltip())
                        .width(item.width())
                        .height(item.height());
                if (item.description() != null) {
                    builder.description(buildPlainBody(item.description(), frame));
                }
                out.add(builder.build());
            }
        }
        return out;
    }

    private static io.papermc.paper.registry.data.dialog.body.PlainMessageDialogBody buildPlainBody(
            TextBodyEntry t, DialogFrame frame
    ) {
        Component comp = t.contents();
        if (t.tooltip() != null) {
            comp = comp.hoverEvent(HoverEvent.showText(t.tooltip()));
        }
        if (t.nativeClick() != null) {
            ClickEvent<?> ce = buildStaticClick(t.nativeClick());
            if (ce != null) comp = comp.clickEvent(ce);
        } else if (t.serverClick() != null) {
            ClickCallback.Options opts = ClickCallback.Options.builder()
                    .uses(ClickCallback.UNLIMITED_USES)
                    .lifetime(frame.callbackLifetime())
                    .build();
            comp = comp.clickEvent(ClickEvent.callback(audience -> {
                if (audience instanceof Player player) {
                    t.serverClick().accept(player);
                }
            }, opts));
        }
        return DialogBody.plainMessage(comp, t.width());
    }

    private static List<DialogInput> buildInputs(List<InputEntry> entries) {
        if (entries.isEmpty()) return List.of();
        List<DialogInput> out = new ArrayList<>(entries.size());
        for (int i = 0, n = entries.size(); i < n; i++) {
            out.add(buildInput(entries.get(i)));
        }
        return out;
    }

    private static DialogInput buildInput(InputEntry entry) {
        return switch (entry) {
            case TextInputEntry t -> buildTextInput(t);
            case BooleanInputEntry b -> DialogInput.bool(b.key(), b.label())
                    .initial(b.initial())
                    .onTrue(b.onTrue())
                    .onFalse(b.onFalse())
                    .build();
            case NumberRangeInputEntry nr -> buildNumberRangeInput(nr);
            case SingleOptionInputEntry so -> buildSingleOptionInput(so);
        };
    }

    private static DialogInput buildTextInput(TextInputEntry t) {
        var b = DialogInput.text(t.key(), t.label())
                .width(t.width())
                .labelVisible(t.labelVisible())
                .initial(t.initial())
                .maxLength(t.maxLength());
        if (t.multiline() != null) {
            b.multiline(TextDialogInput.MultilineOptions.create(t.multiline().maxLines(), t.multiline().height()));
        }
        return b.build();
    }

    private static DialogInput buildNumberRangeInput(NumberRangeInputEntry nr) {
        var b = DialogInput.numberRange(nr.key(), nr.label(), nr.start(), nr.end())
                .width(nr.width())
                .labelFormat(nr.labelFormat());
        if (nr.initial() != null) b.initial(nr.initial());
        if (nr.step() != null) b.step(nr.step());
        return b.build();
    }

    private static DialogInput buildSingleOptionInput(SingleOptionInputEntry so) {
        List<SingleOptionDialogInput.OptionEntry> opts = new ArrayList<>(so.options().size());
        for (OptionEntry o : so.options()) {
            Component display = o.display() != null ? o.display() : Component.text(o.id());
            opts.add(SingleOptionDialogInput.OptionEntry.create(o.id(), display, o.initial()));
        }
        return DialogInput.singleOption(so.key(), so.label(), opts)
                .width(so.width())
                .labelVisible(so.labelVisible())
                .build();
    }

    private static DialogType buildType(DialogFrame frame, ClickCallback.Options cbOpts) {
        ActionButton exit = frame.exitAction() != null ? buildButton(frame.exitAction(), frame, cbOpts) : null;
        return switch (frame.kind()) {
            case NOTICE, AUTO -> frame.noticeAction() != null
                    ? DialogType.notice(buildButton(frame.noticeAction(), frame, cbOpts))
                    : DialogType.notice();
            case CONFIRMATION -> buildConfirmation(frame, cbOpts);
            case MULTI_ACTION -> buildMultiAction(frame, exit, cbOpts);
            case DIALOG_LIST -> buildDialogList(frame, exit);
            case SERVER_LINKS -> DialogType.serverLinks(exit, frame.columns(), frame.buttonWidth());
        };
    }

    private static DialogType buildConfirmation(DialogFrame frame, ClickCallback.Options cbOpts) {
        ActionButton yes = frame.yesButton() != null ? buildButton(frame.yesButton(), frame, cbOpts) : null;
        ActionButton no = frame.noButton() != null ? buildButton(frame.noButton(), frame, cbOpts) : null;
        if (yes != null && no != null) return DialogType.confirmation(yes, no);
        return yes != null ? DialogType.notice(yes) : (no != null ? DialogType.notice(no) : DialogType.notice());
    }

    private static DialogType buildMultiAction(DialogFrame frame, @Nullable ActionButton exit, ClickCallback.Options cbOpts) {
        List<ActionButton> built = new ArrayList<>(frame.buttons().size());
        for (ButtonEntry btn : frame.buttons()) built.add(buildButton(btn, frame, cbOpts));
        if (built.isEmpty()) return exit != null ? DialogType.notice(exit) : DialogType.notice();
        var multi = DialogType.multiAction(built).columns(frame.columns());
        if (exit != null) multi.exitAction(exit);
        return multi.build();
    }

    private static DialogType buildDialogList(DialogFrame frame, @Nullable ActionButton exit) {
        RegistrySet<Dialog> set = resolveDialogRefs(frame);
        if (set.isEmpty()) return exit != null ? DialogType.notice(exit) : DialogType.notice();
        var list = DialogType.dialogList(set).columns(frame.columns()).buttonWidth(frame.buttonWidth());
        if (exit != null) list.exitAction(exit);
        return list.build();
    }

    private static ActionButton buildButton(ButtonEntry btn, DialogFrame frame, ClickCallback.Options cbOpts) {
        var builder = ActionButton.builder(btn.label()).width(btn.width());
        if (btn.tooltip() != null) builder.tooltip(btn.tooltip());
        if (btn.nativeClick() != null) {
            DialogAction action = buildNativeAction(btn.nativeClick());
            if (action != null) builder.action(action);
        } else if (btn.serverClick() != null) {
            boolean oneShot = frame.afterAction() != AfterAction.NONE;
            builder.action(DialogAction.customClick((responseView, audience) -> {
                if (!(audience instanceof Player player)) return;
                if (oneShot && !frame.consumedGate().compareAndSet(false, true)) return;
                btn.invokeLive(player, responseView, frame.inputs());
            }, cbOpts));
        }
        return builder.build();
    }

    static @Nullable ClickEvent<?> buildStaticClick(NativeClick click) {
        String val = click.value().strip();
        if (val.isEmpty()) {
            LOGGER.warn("Skipped empty native dialog click of kind {}", click.kind());
            return null;
        }
        return switch (click.kind()) {
            case URL -> ClickEvent.openUrl(val);
            case COPY -> ClickEvent.copyToClipboard(val);
            case SUGGEST -> ClickEvent.suggestCommand(val);
            case SHOW_DIALOG -> {
                Dialog target = RegistryAccess.registryAccess().getRegistry(RegistryKey.DIALOG).get(Key.key(val));
                if (target == null) {
                    LOGGER.warn("SHOW_DIALOG target '{}' is not registered", val);
                    yield null;
                }
                yield ClickEvent.showDialog(target);
            }
            case COMMAND_TEMPLATE -> {
                LOGGER.warn("COMMAND_TEMPLATE is not supported on ClickEvent");
                yield null;
            }
        };
    }

    private static @Nullable DialogAction buildNativeAction(NativeClick click) {
        String val = click.value().strip();
        if (val.isEmpty()) {
            LOGGER.warn("Skipped empty native dialog action of kind {}", click.kind());
            return null;
        }
        if (click.kind() == com.aether.engine.ui.view.dialog.DialogElements.NativeActionKind.COMMAND_TEMPLATE) {
            return DialogAction.commandTemplate(val);
        }
        ClickEvent<?> ce = buildStaticClick(click);
        return ce != null ? DialogAction.staticAction(ce) : null;
    }

    private static RegistrySet<Dialog> resolveDialogRefs(DialogFrame frame) {
        List<DialogRef> refs = frame.dialogs();
        var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.DIALOG);
        List<Dialog> resolved = new ArrayList<>();
        for (DialogRef ref : refs) {
            if (ref.kind() == RefKind.DIALOG) {
                DialogFrame inline = frame.inlineDialogs().get(ref.id());
                if (inline != null) resolved.add(toPaperDialog(inline));
                else LOGGER.warn("Missing rendered inline dialog ref '{}'", ref.id());
            } else if (ref.kind() == RefKind.REGISTRY) {
                Dialog found = registry.get(Key.key(ref.id()));
                if (found != null) resolved.add(found);
                else LOGGER.warn("Missing registry dialog ref '{}'", ref.id());
            } else if (ref.kind() == RefKind.TAG) {
                var tag = registry.getTag(DialogTagKeys.create(Key.key(ref.id())));
                if (refs.size() == 1) return tag;
                resolved.addAll(tag.resolve(registry));
            }
        }
        return RegistrySet.valueSet(RegistryKey.DIALOG, resolved);
    }
}
