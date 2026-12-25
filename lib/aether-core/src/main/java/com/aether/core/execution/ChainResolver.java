package com.aether.core.execution;

import org.jspecify.annotations.Nullable;

/**
 * Resolves dotted field paths (such as {@code player.name} or {@code filter@main.query}) against
 * a typed object stored inside an {@link ExecutionContext} slot.
 *
 * @param <T> slot value type
 */
@FunctionalInterface
public interface ChainResolver<T> {

    @Nullable String resolve(T target, String fieldPath, @Nullable String qualifier);
}
