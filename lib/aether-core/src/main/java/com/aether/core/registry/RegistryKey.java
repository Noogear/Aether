package com.aether.core.registry;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Strongly typed handle identifying a registry inside a {@link RegistryHub}.
 *
 * @param <T> registered value type
 */
public final class RegistryKey<T> {

    private final AssetKey id;
    private final Class<T> elementType;

    private RegistryKey(AssetKey id, Class<T> elementType) {
        this.id = Objects.requireNonNull(id, "id");
        this.elementType = Objects.requireNonNull(elementType, "elementType");
    }

    public static <T> RegistryKey<T> of(AssetKey id, Class<T> elementType) {
        return new RegistryKey<>(id, elementType);
    }

    public static <T> RegistryKey<T> of(String id, Class<T> elementType) {
        return new RegistryKey<>(AssetKey.parse(id), elementType);
    }

    public AssetKey id() {
        return id;
    }

    public Class<T> elementType() {
        return elementType;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof RegistryKey<?> key && id.equals(key.id);
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }

    @Override
    public String toString() {
        return "RegistryKey[" + id + " : " + elementType.getSimpleName() + "]";
    }
}
