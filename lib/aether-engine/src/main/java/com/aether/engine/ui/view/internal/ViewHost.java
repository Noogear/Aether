package com.aether.engine.ui.view.internal;

import org.jspecify.annotations.Nullable;

/**
 * Engine-internal view-specific lifecycle contract implemented by container and dialog session
 * adapters so all declarative views share one {@link ViewActionExecutor}, {@link ViewState},
 * and {@link ViewSourceStore}.
 */
public interface ViewHost {

    ViewState state();

    ViewSourceStore sources();

    long sessionEpoch();

    boolean isClosed();

    boolean isSuspended();

    default boolean isDialogView() { return false; }

    /** Returns {@code true} if an active container session was externally closed during a command transition. */
    default boolean isLiveContainerReplaced() { return false; }

    /** Returns an optional cleanup action closing the previous container after opening a Dialog replacement. */
    default @Nullable Runnable captureContainerCloser() { return null; }

    default void onLayoutSwitched() {}

    default void armSlot(int slot, long windowMillis) {}

    void flushDirty();

    boolean goBack(boolean silent);

    void closeTerminal(boolean silent, boolean clearNav);

    void detachForTransition(boolean silent);

    void suspendForDialog();

    void resumeFromDialog();

    void syncNavSnapshot();
}
