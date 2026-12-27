package com.aether.engine.ui.view.dialog;

import com.aether.engine.ui.view.dialog.DialogElements.DialogRef;
import com.aether.engine.ui.view.dialog.DialogElements.MultilineSpec;
import com.aether.engine.ui.view.dialog.DialogElements.NativeActionKind;
import com.aether.engine.ui.view.dialog.DialogTemplate.AfterAction;
import com.aether.engine.ui.view.dialog.DialogTemplate.Kind;
import io.papermc.paper.dialog.DialogResponseView;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Package-private rendered Paper Dialog frame bridging {@link DialogRenderer},
 * {@link DialogPaperAssembler}, and headless runtime unit tests without requiring a live server.
 */
record DialogFrame(
        Kind kind,
        Component title,
        @Nullable Component externalTitle,
        boolean canCloseWithEscape,
        boolean pause,
        AfterAction afterAction,
        int columns,
        int buttonWidth,
        Duration callbackLifetime,
        AtomicBoolean consumedGate,
        List<BodyEntry> bodies,
        List<InputEntry> inputs,
        List<ButtonEntry> buttons,
        @Nullable ButtonEntry yesButton,
        @Nullable ButtonEntry noButton,
        @Nullable ButtonEntry noticeAction,
        @Nullable ButtonEntry exitAction,
        List<DialogRef> dialogs,
        Map<String, DialogFrame> inlineDialogs
) {

    sealed interface BodyEntry permits TextBodyEntry, ItemBodyEntry {}

    record TextBodyEntry(
            Component contents,
            int width,
            @Nullable Component tooltip,
            @Nullable NativeClick nativeClick,
            @Nullable Consumer<Player> serverClick
    ) implements BodyEntry {
        static TextBodyEntry plain(Component contents, int width) {
            return new TextBodyEntry(contents, width, null, null, null);
        }
    }

    record ItemBodyEntry(
            ItemStack item,
            @Nullable TextBodyEntry description,
            boolean showDecorations,
            boolean showTooltip,
            int width,
            int height
    ) implements BodyEntry {}

    enum InputKind { TEXT, BOOLEAN, NUMBER_RANGE, SINGLE_OPTION }

    sealed interface InputEntry permits TextInputEntry, BooleanInputEntry, NumberRangeInputEntry, SingleOptionInputEntry {
        String key();
        InputKind kind();
    }

    record TextInputEntry(
            String key, Component label, int width, boolean labelVisible,
            String initial, int maxLength, @Nullable MultilineSpec multiline
    ) implements InputEntry {
        @Override public InputKind kind() { return InputKind.TEXT; }
    }

    record BooleanInputEntry(
            String key, Component label, boolean initial, String onTrue, String onFalse
    ) implements InputEntry {
        @Override public InputKind kind() { return InputKind.BOOLEAN; }
    }

    record NumberRangeInputEntry(
            String key, Component label, float start, float end, int width,
            String labelFormat, @Nullable Float initial, @Nullable Float step
    ) implements InputEntry {
        @Override public InputKind kind() { return InputKind.NUMBER_RANGE; }
    }

    record OptionEntry(String id, @Nullable Component display, boolean initial) {}

    record SingleOptionInputEntry(
            String key, Component label, List<OptionEntry> options, int width, boolean labelVisible
    ) implements InputEntry {
        @Override public InputKind kind() { return InputKind.SINGLE_OPTION; }
    }

    record NativeClick(NativeActionKind kind, String value) {}

    record ButtonEntry(
            String id,
            Component label,
            @Nullable Component tooltip,
            int width,
            @Nullable NativeClick nativeClick,
            @Nullable BiConsumer<Player, Map<String, String>> serverClick
    ) {
        /** Reads submitted values from a live Paper {@link DialogResponseView} according to {@code inputs}. */
        void invokeLive(Player player, DialogResponseView view, List<InputEntry> inputs) {
            if (serverClick == null) return;
            serverClick.accept(player, readResponse(view, inputs));
        }
    }

    static Map<String, String> readResponse(DialogResponseView view, List<InputEntry> inputs) {
        if (inputs.isEmpty()) return Map.of();
        Map<String, String> out = new java.util.LinkedHashMap<>(inputs.size());
        for (int i = 0, n = inputs.size(); i < n; i++) {
            InputEntry in = inputs.get(i);
            String val = switch (in) {
                case TextInputEntry t -> view.getText(t.key());
                case SingleOptionInputEntry so -> view.getText(so.key());
                case BooleanInputEntry b -> {
                    Boolean bv = view.getBoolean(b.key());
                    yield bv == null ? null : (bv ? b.onTrue() : b.onFalse());
                }
                case NumberRangeInputEntry nr -> {
                    Float fv = view.getFloat(nr.key());
                    yield (fv == null || !Float.isFinite(fv)) ? null : formatNumber(fv);
                }
            };
            if (val != null) out.put(in.key(), val);
        }
        return Map.copyOf(out);
    }

    static String formatNumber(float value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e7F) return String.valueOf((long) value);
        return Float.toString(value);
    }
}
