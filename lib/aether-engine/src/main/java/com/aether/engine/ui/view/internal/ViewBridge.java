package com.aether.engine.ui.view.internal;

import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewServices.ActionBarOutput;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Engine-internal runtime bridge decoupling declarative view sessions from live Paper/Folia APIs. */
public interface ViewBridge {

    @Nullable MenuSession open(Player viewer, MenuScreen screen, Runnable onClose);

    @Nullable ItemStack renderItem(
            ItemSpec spec, @Nullable Entry entry, @Nullable ItemRegistry items,
            @Nullable PlaceholderService placeholders, Player viewer, TextParams params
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

    void closeDialog(Player viewer);

    ClickEvent<?> createCallbackClick(Consumer<Player> handler, Duration lifetime);

    void sendMessage(Player viewer, Component message);

    void sendActionBar(Player viewer, Component message);

    void showTitle(Player viewer, Component title, Component subtitle, int fadeInTicks, int stayTicks, int fadeOutTicks);

    void playSound(Player viewer, Key key, float volume, float pitch);

    long nanoTime();

    boolean isOnline(Player viewer);

    /** Live Paper 26.3 / Folia implementation backed by {@link AetherScheduler} and native {@link Dialog}. */
    final class Live implements ViewBridge {

        private static final ClickCallback.Options ONE_SHOT_OPTIONS = ClickCallback.Options.builder()
                .uses(1)
                .lifetime(Duration.ofMinutes(2))
                .build();

        private final ActionBarOutput actionBar = AetherServiceHub.require(ActionBarOutput.class);
        private final AetherScheduler scheduler;

        public Live(AetherScheduler scheduler) {
            this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        }

        @Override
        public @Nullable MenuSession open(Player viewer, MenuScreen screen, Runnable onClose) {
            return screen.open(viewer, ignored -> onClose.run());
        }

        @Override
        public @Nullable ItemStack renderItem(
                ItemSpec spec, @Nullable Entry entry, @Nullable ItemRegistry items,
                @Nullable PlaceholderService placeholders, Player viewer, TextParams params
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
            scheduler.runGlobal(() -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command));
        }

        @Override
        public void runOnEntity(Player viewer, Runnable task) {
            scheduler.runOnEntity(viewer, task, null);
        }

        @Override
        public void deferOnEntity(Player viewer, Runnable task) {
            scheduler.deferOnEntity(viewer, task, null);
        }

        @Override
        public void runOnEntityDelayed(Player viewer, long ticks, Runnable task) {
            scheduler.runOnEntityDelayed(viewer, ticks, task, null);
        }

        @Override
        public void showPrompt(
                Player viewer, Component title, Component label, String initial, int maxLength,
                Consumer<String> onSubmit, Runnable onCancel
        ) {
            AtomicBoolean gate = new AtomicBoolean(false);
            DialogBase base = DialogBase.builder(title)
                    .inputs(List.of(DialogInput.text("value", label).initial(initial).maxLength(maxLength).build()))
                    .canCloseWithEscape(true)
                    .pause(false)
                    .afterAction(DialogBase.DialogAfterAction.WAIT_FOR_RESPONSE)
                    .build();
            ActionButton ok = ActionButton.builder(Component.translatable("gui.done"))
                    .action(DialogAction.customClick((view, aud) -> {
                        if (!gate.compareAndSet(false, true)) return;
                        String raw = view.getText("value");
                        String trimmed = raw != null ? raw.trim() : "";
                        runOnEntity(viewer, () -> onSubmit.accept(trimmed));
                    }, ONE_SHOT_OPTIONS))
                    .build();
            ActionButton cancel = ActionButton.builder(Component.translatable("gui.cancel"))
                    .action(DialogAction.customClick((view, aud) -> {
                        if (gate.compareAndSet(false, true)) runOnEntity(viewer, onCancel);
                    }, ONE_SHOT_OPTIONS))
                    .build();
            viewer.showDialog(Dialog.create(f -> f.empty().base(base).type(DialogType.confirmation(ok, cancel))));
        }

        @Override
        public void showConfirm(
                Player viewer, Component title, Component body, Component okLabel, Component cancelLabel,
                Runnable onConfirm, Runnable onCancel
        ) {
            AtomicBoolean gate = new AtomicBoolean(false);
            DialogBase base = DialogBase.builder(title)
                    .body(List.of(DialogBody.plainMessage(body)))
                    .canCloseWithEscape(true)
                    .pause(false)
                    .afterAction(DialogBase.DialogAfterAction.WAIT_FOR_RESPONSE)
                    .build();
            ActionButton ok = ActionButton.builder(okLabel)
                    .action(DialogAction.customClick((view, aud) -> {
                        if (gate.compareAndSet(false, true)) runOnEntity(viewer, onConfirm);
                    }, ONE_SHOT_OPTIONS))
                    .build();
            ActionButton cancel = ActionButton.builder(cancelLabel)
                    .action(DialogAction.customClick((view, aud) -> {
                        if (gate.compareAndSet(false, true)) runOnEntity(viewer, onCancel);
                    }, ONE_SHOT_OPTIONS))
                    .build();
            viewer.showDialog(Dialog.create(f -> f.empty().base(base).type(DialogType.confirmation(ok, cancel))));
        }

        @Override public void closeDialog(Player viewer) { viewer.closeDialog(); }

        @Override
        public ClickEvent<?> createCallbackClick(Consumer<Player> handler, Duration lifetime) {
            Objects.requireNonNull(handler, "handler");
            Objects.requireNonNull(lifetime, "lifetime");
            ClickCallback.Options opts = ClickCallback.Options.builder()
                    .uses(ClickCallback.UNLIMITED_USES)
                    .lifetime(lifetime)
                    .build();
            return ClickEvent.callback(audience -> {
                if (audience instanceof Player player) {
                    handler.accept(player);
                }
            }, opts);
        }

        @Override public void sendMessage(Player viewer, Component message) { viewer.sendMessage(message); }
        @Override public void sendActionBar(Player viewer, Component message) {
            actionBar.send(viewer, message);
        }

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
