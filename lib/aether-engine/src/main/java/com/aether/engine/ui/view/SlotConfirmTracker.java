package com.aether.engine.ui.view;

import com.aether.engine.ui.menu.MenuSession;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Lightweight inline two-click confirmation tracker for destructive/expensive menu actions
 * (avoids modal dialog fatigue for frequent confirm clicks). First click arms the slot with a
 * warning icon; a second click within {@code confirmWindowMillis} confirms and disarms.
 */
public final class SlotConfirmTracker {

    public static final long DEFAULT_WINDOW_MS = 4_000L;

    private final long windowNanos;
    private final LongSupplier nanoClock;
    private int armedSlot = -1;
    private long armedUntilNanos;
    private @Nullable ItemStack restoreIcon;

    public SlotConfirmTracker() {
        this(DEFAULT_WINDOW_MS, System::nanoTime);
    }

    public SlotConfirmTracker(long confirmWindowMillis) {
        this(confirmWindowMillis, System::nanoTime);
    }

    SlotConfirmTracker(long confirmWindowMillis, LongSupplier nanoClock) {
        if (confirmWindowMillis < 250L) {
            throw new IllegalArgumentException("confirmWindowMillis must be >= 250: " + confirmWindowMillis);
        }
        this.windowNanos = confirmWindowMillis * 1_000_000L;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    /**
     * Evaluates a click on {@code slot}:
     * <ul>
     *   <li>First click (or expired): arms {@code slot}, displays {@code confirmIcon}, returns {@code false}.</li>
     *   <li>Second click on the same armed slot before expiry: disarms, restores {@code originalIcon}, returns {@code true}.</li>
     * </ul>
     */
    public boolean clickOrConfirm(
            MenuSession session,
            int slot,
            @Nullable ItemStack originalIcon,
            ItemStack confirmIcon
    ) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(confirmIcon, "confirmIcon");
        long now = nanoClock.getAsLong();
        if (armedSlot == slot && (armedUntilNanos - now) > 0L) {
            disarm(session);
            return true;
        }
        if (armedSlot >= 0 && armedSlot != slot) {
            session.updateSlot(armedSlot, restoreIcon);
        }
        armedSlot = slot;
        armedUntilNanos = now + windowNanos;
        restoreIcon = originalIcon;
        session.updateSlot(slot, confirmIcon);
        session.broadcastChanges();
        return false;
    }

    /** Returns whether {@code slot} is currently armed and unexpired. */
    public boolean isArmed(int slot) {
        return armedSlot == slot && (armedUntilNanos - nanoClock.getAsLong()) > 0L;
    }

    /** Clears any armed confirmation and restores the slot's original icon. */
    public void disarm(MenuSession session) {
        Objects.requireNonNull(session, "session");
        if (armedSlot < 0) return;
        int prevSlot = armedSlot;
        ItemStack prevIcon = restoreIcon;
        armedSlot = -1;
        restoreIcon = null;
        if (!session.isClosed()) {
            session.updateSlot(prevSlot, prevIcon);
            session.broadcastChanges();
        }
    }

    /** Clears any armed confirmation state without touching menu slots (e.g. on page flip or tab switch). */
    public void disarmQuietly() {
        armedSlot = -1;
        armedUntilNanos = 0L;
        restoreIcon = null;
    }
}
