package com.aether.engine.ui.view;

import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.DeclarativeParams.SlotSnapshot;
import com.aether.engine.ui.view.DeclarativeState.DirtyLevel;
import com.aether.engine.ui.view.MenuDataSource.MenuItemEntry;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

/**
 * Package-private view-agnostic host contract shared by Chest ({@link DeclarativeSession}) and
 * Paper Dialog ({@link DeclarativeDialogSession}) sessions so both run on one
 * {@link DeclarativeActionExecutor}.
 */
interface DeclarativeViewHost {

    Player viewer();

    DeclarativeMenu.Services services();

    long sessionEpoch();

    boolean isClosed();

    boolean isSuspended();

    default boolean isDialogView() { return false; }

    /** Returns {@code true} if an active container session was externally closed during a command transition. */
    default boolean isLiveContainerReplaced() { return false; }

    /** Returns an optional cleanup action closing the previous Chest container after opening a Dialog replacement. */
    default @Nullable Runnable captureContainerCloser() { return null; }

    void switchLayout(String tabId);

    void navigatePage(@Nullable String explicitSrc, MenuAction.PageOp op, int exactPage);

    void applyFilter(@Nullable String explicitSrc, MenuAction.FilterOp op, @Nullable String key, @Nullable String val);

    void markDirty(DirtyLevel level, char @Nullable [] symbols);

    void flushDirty();

    default void armSlot(int slot, long windowMillis) {}

    void setVar(String key, String value, boolean untrusted);

    void toggleVar(String key);

    void incVar(String key, double delta, boolean integerStep, double min, double max);

    boolean goBack(boolean silent);

    void closeTerminal(boolean silent, boolean clearNav);

    void detachForTransition(boolean silent);

    void suspendForDialog();

    void resumeFromDialog();

    DeclarativeParams paramsFor(
            @Nullable String sourceId, @Nullable SlotSnapshot slot,
            @Nullable MenuItemEntry entry, @Nullable MenuClick click
    );

    MenuCondition.EvalContext conditionContext(DeclarativeParams params);

    void syncNavSnapshot();
}
