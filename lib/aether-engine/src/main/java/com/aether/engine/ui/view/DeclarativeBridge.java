package com.aether.engine.ui.view;

import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.dialog.FormDialog;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.MenuDataSource.MenuItemEntry;
import io.papermc.paper.registry.data.dialog.DialogBase;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** Package-private runtime bridge decoupling declarative menus from live Paper APIs for testing. */
interface DeclarativeBridge {

    @Nullable MenuSession open(Player viewer, MenuScreen screen, Runnable onClose);

    @Nullable ItemStack renderItem(
            ItemSpec spec, @Nullable MenuItemEntry entry, @Nullable ItemRegistry items,
            @Nullable PlaceholderService placeholders, Player viewer, DeclarativeParams params
    );

    void runPlayerCommand(Player viewer, String command);

    void runConsoleCommand(String command);

    void runOnEntity(Player viewer, Runnable task);

    void deferOnEntity(Player viewer, Runnable task);

    void runOnEntityDelayed(Player viewer, long ticks, Runnable task);

    void showPrompt(
            Player viewer, Component title, Component label, String initial, int maxLength,
            Consumer<String> onSubmit, Runnable onCancel
    );

    void showConfirm(
            Player viewer, Component title, Component body, Component okLabel, Component cancelLabel,
            Runnable onConfirm, Runnable onCancel
    );

    void showDialogFrame(Player viewer, DialogFrame frame);

    void closeDialog(Player viewer);

    void sendMessage(Player viewer, Component message);

    void sendActionBar(Player viewer, Component message);

    void showTitle(Player viewer, Component title, Component subtitle, int fadeInTicks, int stayTicks, int fadeOutTicks);

    void playSound(Player viewer, Key key, float volume, float pitch);

    long nanoTime();

    boolean isOnline(Player viewer);

    /** Live Paper 26.3 / Folia implementation backed by {@link AetherScheduler} and {@link FormDialog}. */
    final class Live implements DeclarativeBridge {

        private final @Nullable AetherScheduler scheduler;

        Live(@Nullable AetherScheduler scheduler) { this.scheduler = scheduler; }

        @Override
        public @Nullable MenuSession open(Player viewer, MenuScreen screen, Runnable onClose) {
            return screen.open(viewer, ignored -> onClose.run());
        }

        @Override
        public @Nullable ItemStack renderItem(
                ItemSpec spec, @Nullable MenuItemEntry entry, @Nullable ItemRegistry items,
                @Nullable PlaceholderService placeholders, Player viewer, DeclarativeParams params
        ) {
            if (spec.isAir()) return null;
            return (entry != null && entry.prototype() != null)
                    ? spec.applyOverlay(entry.prototype(), items, placeholders, viewer, params)
                    : spec.build(items, placeholders, viewer, params);
        }

        @Override
        public void runPlayerCommand(Player viewer, String command) {
            Bukkit.dispatchCommand(viewer, command);
        }

        @Override
        public void runConsoleCommand(String command) {
            if (scheduler != null) scheduler.runGlobal(() -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command));
            else Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
        }

        @Override
        public void runOnEntity(Player viewer, Runnable task) {
            if (scheduler != null) scheduler.runOnEntity(viewer, task, null);
            else if (viewer.isOnline()) task.run();
        }

        @Override
        public void deferOnEntity(Player viewer, Runnable task) {
            if (scheduler != null) scheduler.deferOnEntity(viewer, task, null);
            else if (viewer.isOnline()) task.run();
        }

        @Override
        public void runOnEntityDelayed(Player viewer, long ticks, Runnable task) {
            if (scheduler != null) scheduler.runOnEntityDelayed(viewer, ticks, task, null);
            else if (viewer.isOnline()) task.run();
        }

        @Override
        public void showPrompt(
                Player viewer, Component title, Component label, String initial, int maxLength,
                Consumer<String> onSubmit, Runnable onCancel
        ) {
            var dialog = FormDialog.builder(title)
                    .text("value", label, initial, maxLength)
                    .afterAction(DialogBase.DialogAfterAction.WAIT_FOR_RESPONSE)
                    .submitButton(Component.translatable("gui.done"), (aud, resp) -> runOnEntity(viewer, () -> onSubmit.accept(resp.trimmedText("value"))))
                    .cancelButton(Component.translatable("gui.cancel"), aud -> runOnEntity(viewer, onCancel))
                    .build();
            viewer.showDialog(dialog);
        }

        @Override
        public void showConfirm(
                Player viewer, Component title, Component body, Component okLabel, Component cancelLabel,
                Runnable onConfirm, Runnable onCancel
        ) {
            var dialog = FormDialog.builder(title)
                    .bodyLines(List.of(body))
                    .afterAction(DialogBase.DialogAfterAction.WAIT_FOR_RESPONSE)
                    .submitButton(okLabel, (aud, ignored) -> runOnEntity(viewer, onConfirm))
                    .cancelButton(cancelLabel, aud -> runOnEntity(viewer, onCancel))
                    .build();
            viewer.showDialog(dialog);
        }

        @Override
        public void showDialogFrame(Player viewer, DialogFrame frame) {
            viewer.showDialog(DialogPaperAssembler.toPaperDialog(frame));
        }

        @Override public void closeDialog(Player viewer) { viewer.closeDialog(); }
        @Override public void sendMessage(Player viewer, Component message) { viewer.sendMessage(message); }
        @Override public void sendActionBar(Player viewer, Component message) { viewer.sendActionBar(message); }

        @Override
        public void showTitle(Player viewer, Component title, Component subtitle, int in, int stay, int out) {
            Title.Times times = Title.Times.times(
                    Duration.ofMillis(in * 50L), Duration.ofMillis(stay * 50L), Duration.ofMillis(out * 50L)
            );
            viewer.showTitle(Title.title(title, subtitle, times));
        }

        @Override
        public void playSound(Player viewer, Key key, float volume, float pitch) {
            viewer.playSound(Sound.sound(Objects.requireNonNull(key, "key"), Sound.Source.MASTER, volume, pitch));
        }

        @Override public long nanoTime() { return System.nanoTime(); }
        @Override public boolean isOnline(Player viewer) { return viewer.isOnline(); }
    }
}
