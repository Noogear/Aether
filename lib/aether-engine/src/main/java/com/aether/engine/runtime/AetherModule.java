package com.aether.engine.runtime;

import com.aether.core.kernel.ComponentContext;

import java.util.List;

/**
 * Declarative installation unit mounted onto an {@link AetherPlugin}'s {@link ComponentContext}.
 */
public interface AetherModule {

    String moduleId();

    /** Lower values install first. */
    default int priority() {
        return 0;
    }

    /** Service classes that must already be registered before {@link #install} executes. */
    default List<Class<?>> requiredServices() {
        return List.of();
    }

    void install(ComponentContext context);
}
