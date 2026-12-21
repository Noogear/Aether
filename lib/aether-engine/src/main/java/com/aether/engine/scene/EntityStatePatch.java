package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable pre-compiled MC 26.3 entity {@code SynchedEntityData} snapshot covering every vanilla
 * entity type, variant, age, color, and mob-specific state via native offline entity loading.
 * <p>
 * <b>Lifecycle contract:</b> Always compile and cache patches on cold paths (startup/config reload
 * on the server/global thread); never call {@link #compile} on hot tick, movement, or Netty paths.
 */
@ThreadSafe
public final class EntityStatePatch {

    private static final DataValue<?>[] EMPTY_VALUES = new DataValue<?>[0];

    private final EntityType entityType;
    private final DataValue<?>[] values;
    private final DataValue<?>[] defaults;
    private final float width;
    private final float height;
    private final float eyeHeight;

    private EntityStatePatch(
            EntityType entityType,
            DataValue<?>[] values,
            DataValue<?>[] defaults,
            float width,
            float height,
            float eyeHeight
    ) {
        this.entityType = Objects.requireNonNull(entityType, "entityType");
        this.values = values;
        this.defaults = defaults;
        this.width = width;
        this.height = height;
        this.eyeHeight = eyeHeight;
    }

    /** Creates an empty patch for {@code entityType} (zero overrides). */
    public static EntityStatePatch empty(EntityType entityType) {
        return new EntityStatePatch(entityType, EMPTY_VALUES, EMPTY_VALUES, 0.0F, 0.0F, 0.0F);
    }

    /**
     * Compiles arbitrary vanilla entity NBT properties plus ergonomic shorthands ({@code baby},
     * {@code sitting}, {@code silent}, {@code no-gravity}) into an immutable {@code SynchedEntityData}
     * patch using the active server's overworld template registries.
     */
    @TickThreadOnly
    public static EntityStatePatch compile(EntityType entityType, Map<String, Object> properties) {
        return NativeEntityCompiler.compile(null, entityType, properties);
    }

    /** Compiles entity properties using an explicit {@link World} template context. */
    @TickThreadOnly
    public static EntityStatePatch compile(
            @Nullable World templateWorld, EntityType entityType, Map<String, Object> properties
    ) {
        return NativeEntityCompiler.compile(templateWorld, entityType, properties);
    }

    /**
     * Compiles a minimal differential overlay patch representing only the {@code SynchedEntityData}
     * entries that change when transitioning from {@code baseProperties} to {@code overlayProperties}
     * (e.g. fox sleeping, armadillo scared, wolf sitting).
     */
    @TickThreadOnly
    public static EntityStatePatch compileOverlay(
            @Nullable World templateWorld,
            EntityType entityType,
            Map<String, Object> baseProperties,
            Map<String, Object> overlayProperties
    ) {
        return NativeEntityCompiler.compileOverlay(templateWorld, entityType, baseProperties, overlayProperties);
    }

    static EntityStatePatch ofRaw(
            EntityType entityType,
            DataValue<?>[] sortedValues,
            DataValue<?>[] sortedDefaults,
            float width,
            float height,
            float eyeHeight
    ) {
        return new EntityStatePatch(entityType, sortedValues, sortedDefaults, width, height, eyeHeight);
    }

    public EntityType entityType() { return entityType; }
    public int entryCount() { return values.length; }
    public boolean isEmpty() { return values.length == 0; }
    public float width() { return width; }
    public float height() { return height; }
    public float eyeHeight() { return eyeHeight; }

    DataValue<?>[] rawValues() { return values; }
    DataValue<?>[] rawDefaults() { return defaults; }

    @Nullable DataValue<?> findValue(int id) {
        return binarySearchById(values, id);
    }

    @Nullable DataValue<?> findDefault(int id) {
        return binarySearchById(defaults, id);
    }

    static @Nullable DataValue<?> binarySearchById(DataValue<?>[] sorted, int targetId) {
        int lo = 0;
        int hi = sorted.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int id = sorted[mid].id();
            if (id == targetId) return sorted[mid];
            if (id < targetId) lo = mid + 1;
            else hi = mid - 1;
        }
        return null;
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof EntityStatePatch other)) return false;
        return entityType == other.entityType && Arrays.equals(values, other.values);
    }

    @Override
    public int hashCode() {
        return 31 * entityType.hashCode() + Arrays.hashCode(values);
    }

    @Override
    public String toString() {
        return "EntityStatePatch[type=" + entityType + ", entries=" + values.length + "]";
    }
}
