package com.aether.compat.craftengine;

import com.aether.gameplay.protection.ProtectionAction;

/**
 * Explicit CraftEngine block and furniture protection actions distinguishing pre-check
 * probes from committed world mutations.
 */
public enum CraftEngineAction {
    /** Pre-check before placing a custom block. */
    BLOCK_ATTEMPT_PLACE(ProtectionAction.CUSTOM_BLOCK_PLACE, true),
    /** Committed placement of a custom block. */
    BLOCK_PLACE(ProtectionAction.CUSTOM_BLOCK_PLACE, false),
    /** Break of a custom block. */
    BLOCK_BREAK(ProtectionAction.CUSTOM_BLOCK_BREAK, false),
    /** Interaction with a custom block. */
    BLOCK_INTERACT(ProtectionAction.CUSTOM_BLOCK_INTERACT, false),
    /** Pre-check before placing furniture. */
    FURNITURE_ATTEMPT_PLACE(ProtectionAction.FURNITURE_PLACE, true),
    /** Committed placement of furniture. */
    FURNITURE_PLACE(ProtectionAction.FURNITURE_PLACE, false),
    /** Pre-check hit on furniture before breaking. */
    FURNITURE_HIT(ProtectionAction.FURNITURE_BREAK, true),
    /** Committed break of furniture. */
    FURNITURE_BREAK(ProtectionAction.FURNITURE_BREAK, false),
    /** Interaction with furniture. */
    FURNITURE_INTERACT(ProtectionAction.FURNITURE_INTERACT, false);

    private final ProtectionAction protectionAction;
    private final boolean preCheck;

    CraftEngineAction(ProtectionAction protectionAction, boolean preCheck) {
        this.protectionAction = protectionAction;
        this.preCheck = preCheck;
    }

    /** Maps this CraftEngine action to the corresponding pure {@link ProtectionAction}. */
    public ProtectionAction protectionAction() {
        return protectionAction;
    }

    /** Returns {@code true} when this action is a pre-check that must not trigger mutation side effects. */
    public boolean isPreCheck() {
        return preCheck;
    }
}
