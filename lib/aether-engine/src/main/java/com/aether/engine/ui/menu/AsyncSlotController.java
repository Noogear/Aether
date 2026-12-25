package com.aether.engine.ui.menu;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.runtime.AetherScheduler;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Consumer;

/**
 * Single-flight asynchronous slot renderer.
 * Displays a placeholder immediately, executes the async render off-tick, discards stale
 * completions via per-slot generation tokens after page flips or menu closure, and applies
 * the resolved {@link ItemStack} safely on the viewer's entity tick thread.
 */
@TickThreadOnly
final class AsyncSlotController {

    private static final Logger LOGGER = LoggerFactory.getLogger(AsyncSlotController.class);

    private final MenuSession session;
    private final Executor dispatch;
    private final AtomicLongArray generations;

    AsyncSlotController(MenuSession session, AetherScheduler scheduler) {
        this(session, task -> scheduler.runOnEntity(session.viewer(), task, null));
    }

    AsyncSlotController(MenuSession session, Executor dispatch) {
        this.session = session;
        this.dispatch = dispatch;
        this.generations = new AtomicLongArray(session.size());
    }

    /** Invalidates any in-flight async completion targeting {@code slot}. */
    void invalidate(int slot) {
        if (slot >= 0 && slot < generations.length()) {
            generations.incrementAndGet(slot);
        }
    }

    /** Invalidates all in-flight completions across the entire session (e.g., on page flip or close). */
    void invalidateAll() {
        for (int i = 0, n = generations.length(); i < n; i++) {
            generations.incrementAndGet(i);
        }
    }

    /**
     * Immediately places {@code placeholder} into {@code slot} (preserving or setting {@code onClick})
     * and binds {@code future} so its completion updates {@code slot} only if still current and open.
     */
    void renderAsync(
            int slot,
            @Nullable ItemStack placeholder,
            CompletableFuture<@Nullable ItemStack> future,
            @Nullable Consumer<MenuClick> onClick,
            boolean updateHandler
    ) {
        if (session instanceof NativeContainerMenu nativeMenu) {
            nativeMenu.applyAsyncPlaceholder(slot, placeholder, onClick, updateHandler);
        } else {
            if (session.isClosed()) {
                return;
            }
            if (updateHandler) {
                session.setSlot(slot, placeholder, onClick);
            } else {
                session.updateSlot(slot, placeholder);
            }
        }
        long token = generations.incrementAndGet(slot);
        future.whenComplete((resolved, error) -> {
            if (error != null) {
                LOGGER.warn("Async menu slot {} failed to resolve", slot, error);
                return;
            }
            if (session.isClosed() || generations.get(slot) != token) return;
            dispatch.execute(() -> {
                if (session.isClosed() || generations.get(slot) != token) {
                    return;
                }
                session.updateSlot(slot, resolved);
                session.broadcastChanges();
            });
        });
    }
}
