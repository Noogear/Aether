package com.aether.core.execution;

/**
 * Terminal or suspension outcome produced by executing an {@link ActionProgram}.
 */
public enum ActionOutcome {
    COMPLETED,
    RETURNED,
    SUSPENDED,
    CANCELLED
}
