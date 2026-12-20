package com.aether.core.kernel;

/** Lifecycle contract for autonomous components managed by {@link ComponentContainer}. */
public interface ComponentLifecycle {

    /** Lower values start earlier and stop later. */
    default int priority() {
        return 0;
    }

    void onStart(ComponentContext context) throws Exception;

    default void onStop() throws Exception {}
}
