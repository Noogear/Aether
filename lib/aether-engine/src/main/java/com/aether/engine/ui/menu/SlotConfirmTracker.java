package com.aether.engine.ui.menu;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Inline two-click confirmation state tracker for destructive or expensive menu actions.
 * Supports both declarative dynamic-window arming ({@link #arm(int, long)} / {@link #isArmed(int)})
 * and imperative slot icon swapping ({@link #clickOrConfirm}).
 */
@TickThreadOnly
public final class SlotConfirmTracker {

    public static final long DEFAULT_WINDOW_MS = 4_000L;
    public static final long MIN_WINDOW_MS = 250L;

    private final long defaultWindowMillis;
    private final LongSupplier nanoClock;
    private int armedSlot = -1;
    private long armedUntilNanos;
    private @Nullable ItemStack restoreIcon;

    public SlotConfirmTracker() {
        this(DEFAULT_WINDOW_MS, System::nanoTime);
    }

    public SlotConfirmTracker(long defaultWindowMillis) {
        this(defaultWindowMillis, System::nanoTime);
    }

    public SlotConfirmTracker(long defaultWindowMillis, LongSupplier nanoClock) {
        if (defaultWindowMillis < MIN_WINDOW_MS) {
            throw new IllegalArgumentException("defaultWindowMillis must be >= " + MIN_WINDOW_MS + ": " + defaultWindowMillis);
        }
        this.defaultWindowMillis = defaultWindowMillis;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    /** Arms {@code slot} for {@code windowMillis}, returning any previously armed distinct slot or {@code -1}. */
    public int arm(int slot, long windowMillis) {
        if (slot < 0) throw new IllegalArgumentException("slot must be >= 0: " + slot);
        if (windowMillis < MIN_WINDOW_MS) {
            throw new IllegalArgumentException("windowMillis must be >= " + MIN_WINDOW_MS + ": " + windowMillis);
        }
        int prev = (armedSlot >= 0 && armedSlot != slot) ? armedSlot : -1;
        armedSlot = slot;
        armedUntilNanos = nanoClock.getAsLong() + windowMillis * 1_000_000L;
        restoreIcon = null;
        return prev;
    }

    /** Returns the currently armed unexpired slot index, or {@code -1} if none is active. */
    public int armedSlot() {
        return (armedSlot >= 0 && (armedUntilNanos - nanoClock.getAsLong()) > 0L) ? armedSlot : -1;
    }

    /** Returns whether {@code slot} is currently armed and unexpired. */
    public boolean isArmed(int slot) {
        return armedSlot == slot && (armedUntilNanos - nanoClock.getAsLong()) > 0L;
    }

    /** Disarms any active slot without mutating a session, returning the cleared slot index or {@code -1}. */
    public int disarmQuietly() {
        int prev = armedSlot;
        armedSlot = -1;
        armedUntilNanos = 0L;
        restoreIcon = null;
        return prev;
    }

    /**
     * Imperative two-click helper swapping icons directly on {@code session}:
     * first click arms {@code slot} with {@code confirmIcon} and returns {@code false};
     * second click before expiry disarms, restores {@code originalIcon}, and returns {@code true}.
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
        armedUntilNanos = now + defaultWindowMillis * 1_000_000L;
        restoreIcon = originalIcon;
        session.updateSlot(slot, confirmIcon);
        session.broadcastChanges();
        return false;
    }

    /** Clears any armed confirmation and restores the slot's original icon on {@code session}. */
    public void disarm(MenuSession session) {
        Objects.requireNonNull(session, "session");
        if (armedSlot < 0) return;
        int prevSlot = armedSlot;
        ItemStack prevIcon = restoreIcon;
        disarmQuietly();
        if (!session.isClosed()) {
            session.updateSlot(prevSlot, prevIcon);
            session.broadcastChanges();
        }
    }
}
