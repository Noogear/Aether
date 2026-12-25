package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.runtime.AetherScheduler;
import org.bukkit.World;
import org.bukkit.entity.Armadillo;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pose;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Immutable pre-compiled MC 26.3 entity {@code SynchedEntityData} snapshot compiled offline from
 * pure vanilla NBT ({@code Entity#load}) and strongly typed Paper {@link Entity} customizers.
 * <p>
 * <b>Lifecycle contract:</b> Always compile and cache patches on cold paths (startup or config
 * reload on the server/global thread); never invoke compilation on hot tick, movement, or Netty paths.
 */
@ThreadSafe
public final class EntityStatePatch {

    private static final Object[] EMPTY_VALUES = new Object[0];

    private final EntityType entityType;
    private final Object[] values;
    private final Object[] defaults;
    private final float width;
    private final float height;
    private final float eyeHeight;

    private EntityStatePatch(
            EntityType entityType, Object[] values, Object[] defaults,
            float width, float height, float eyeHeight
    ) {
        this.entityType = entityType;
        this.values = values;
        this.defaults = defaults;
        this.width = width;
        this.height = height;
        this.eyeHeight = eyeHeight;
    }

    /** Static entity bounding-box and eye-height dimensions directly from MC 26.3 registries. */
    public record Dimensions(float width, float height, float eyeHeight) {}

    /** Immutable batch compilation descriptor for {@link #compileBatchAsync}. */
    public record CompileRequest(
            EntityType entityType,
            Map<String, Object> nbt,
            @Nullable Map<String, Object> overlayNbt,
            @Nullable Consumer<Entity> customizer,
            @Nullable Consumer<Entity> overlayCustomizer,
            @Nullable Consumer<String> warningSink
    ) {
        public CompileRequest {
            Objects.requireNonNull(entityType, "entityType");
            nbt = Map.copyOf(Objects.requireNonNull(nbt, "nbt"));
            overlayNbt = overlayNbt != null ? Map.copyOf(overlayNbt) : null;
        }
    }

    /** Creates an empty patch for {@code entityType} populated with static default dimensions. */
    public static EntityStatePatch empty(EntityType entityType) {
        Dimensions dims = defaultDimensions(entityType, false);
        return new EntityStatePatch(entityType, EMPTY_VALUES, EMPTY_VALUES, dims.width(), dims.height(), dims.eyeHeight());
    }

    /** Returns static adult bounding-box and eye-height dimensions for {@code entityType} from any thread. */
    public static Dimensions defaultDimensions(EntityType entityType) {
        return NativeEntityModifiers.defaultDimensions(entityType, false);
    }

    /** Returns static bounding-box and eye-height dimensions for {@code entityType} (with 0.5x baby scaling). */
    public static Dimensions defaultDimensions(EntityType entityType, boolean baby) {
        return NativeEntityModifiers.defaultDimensions(entityType, baby);
    }

    /** Creates a fluent builder for compiling a base or overlay {@link EntityStatePatch}. */
    public static Builder builder(EntityType entityType) { return new Builder(entityType); }

    /** Returns a composable modifier setting an entity's {@link Pose} without firing Bukkit pose events. */
    public static Consumer<Entity> pose(Pose pose) { return NativeEntityModifiers.pose(pose); }

    /** Returns a composable modifier setting {@code LivingEntity} hand-use and riptide spin-attack flags. */
    public static Consumer<Entity> livingFlags(boolean usingItem, boolean offhand, boolean spinAttack) {
        return NativeEntityModifiers.livingFlags(usingItem, offhand, spinAttack);
    }

    /** Returns a composable modifier toggling {@code Blaze}'s charged fire state. */
    public static Consumer<Entity> blazeCharged(boolean charged) { return NativeEntityModifiers.blazeCharged(charged); }

    /** Returns a composable modifier toggling {@code Creaking}'s active glow state without a player target. */
    public static Consumer<Entity> creakingActive(boolean active) { return NativeEntityModifiers.creakingActive(active); }

    /** Returns a composable modifier transitioning {@code Armadillo} to any of its 4 shell states. */
    public static Consumer<Entity> armadilloState(Armadillo.State state) { return NativeEntityModifiers.armadilloState(state); }

    /** Compiles pure vanilla NBT properties into an immutable {@code SynchedEntityData} patch. */
    @TickThreadOnly
    public static EntityStatePatch compile(EntityType entityType, Map<String, Object> nbt) {
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(nbt, "nbt");
        return NativeEntityCompiler.compile(null, entityType, nbt, null, null);
    }

    /**
     * Compiles a batch of base and overlay requests in a single global tick hop, safe to call from
     * async two-phase reload threads (executes inline without hops when already on a tick thread).
     */
    public static CompletableFuture<List<EntityStatePatch>> compileBatchAsync(
            AetherScheduler scheduler, @Nullable World templateWorld, List<CompileRequest> requests
    ) {
        return NativeEntityCompiler.compileBatchAsync(scheduler, templateWorld, requests);
    }

    static EntityStatePatch ofRaw(
            EntityType entityType, Object[] sortedValues, Object[] sortedDefaults,
            float width, float height, float eyeHeight
    ) {
        return new EntityStatePatch(entityType, sortedValues, sortedDefaults, width, height, eyeHeight);
    }

    public EntityType entityType() { return entityType; }
    public int entryCount() { return values.length; }
    public boolean isEmpty() { return values.length == 0; }
    public float width() { return width; }
    public float height() { return height; }
    public float eyeHeight() { return eyeHeight; }

    Object[] rawValues() { return values; }
    Object[] rawDefaults() { return defaults; }

    @Override
    public boolean equals(@Nullable Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof EntityStatePatch other)) return false;
        return entityType == other.entityType && Arrays.equals(values, other.values);
    }

    @Override
    public int hashCode() { return 31 * entityType.hashCode() + Arrays.hashCode(values); }

    @Override
    public String toString() { return "EntityStatePatch[type=" + entityType + ", entries=" + values.length + "]"; }

    /** Fluent cold-path builder composing pure vanilla NBT and typed Paper {@link Entity} customizers. */
    public static final class Builder {

        private final EntityType entityType;
        private final Map<String, Object> nbt = new LinkedHashMap<>();
        private @Nullable Consumer<Entity> customizer;
        private @Nullable Consumer<String> warningSink;

        private Builder(EntityType entityType) {
            this.entityType = Objects.requireNonNull(entityType, "entityType");
        }

        public Builder nbt(String key, Object value) {
            nbt.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder nbt(Map<String, Object> properties) {
            Objects.requireNonNull(properties, "properties");
            for (var entry : properties.entrySet()) {
                nbt(entry.getKey(), entry.getValue());
            }
            return this;
        }

        public Builder baby(boolean baby) {
            nbt.put("IsBaby", baby);
            nbt.put("Age", baby ? -24_000 : 0);
            return this;
        }

        public Builder sitting(boolean sitting) { return nbt("Sitting", sitting); }
        public Builder silent(boolean silent) { return nbt("Silent", silent); }
        public Builder noGravity(boolean noGravity) { return nbt("NoGravity", noGravity); }
        public Builder invulnerable(boolean invulnerable) { return nbt("Invulnerable", invulnerable); }

        public <E extends Entity> Builder configure(Class<E> type, Consumer<E> mutator) {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(mutator, "mutator");
            Class<? extends Entity> entityClass = entityType.getEntityClass();
            if (entityClass == null || !type.isAssignableFrom(entityClass)) {
                throw new IllegalArgumentException("Modifier for " + type.getSimpleName() + " incompatible with " + entityType);
            }
            return configure(entity -> mutator.accept(type.cast(entity)));
        }

        public Builder configure(Consumer<Entity> mutator) {
            Objects.requireNonNull(mutator, "mutator");
            this.customizer = this.customizer == null ? mutator : this.customizer.andThen(mutator);
            return this;
        }

        public Builder pose(Pose pose) { return configure(EntityStatePatch.pose(pose)); }
        public Builder livingFlags(boolean usingItem, boolean offhand, boolean spinAttack) {
            Class<? extends Entity> entityClass = entityType.getEntityClass();
            if (entityClass == null || !org.bukkit.entity.LivingEntity.class.isAssignableFrom(entityClass)) {
                throw new IllegalArgumentException("livingFlags requires a LivingEntity, got: " + entityType);
            }
            return configure(EntityStatePatch.livingFlags(usingItem, offhand, spinAttack));
        }
        public Builder blazeCharged(boolean charged) {
            requireEntityType(EntityType.BLAZE, "blazeCharged");
            return configure(EntityStatePatch.blazeCharged(charged));
        }
        public Builder creakingActive(boolean active) {
            requireEntityType(EntityType.CREAKING, "creakingActive");
            return configure(EntityStatePatch.creakingActive(active));
        }
        public Builder armadilloState(Armadillo.State state) {
            requireEntityType(EntityType.ARMADILLO, "armadilloState");
            return configure(EntityStatePatch.armadilloState(state));
        }

        private void requireEntityType(EntityType expected, String modifierName) {
            if (entityType != expected) {
                throw new IllegalArgumentException(modifierName + " requires " + expected + ", got: " + entityType);
            }
        }

        public Builder onWarning(@Nullable Consumer<String> warningSink) {
            this.warningSink = warningSink;
            return this;
        }

        @TickThreadOnly
        public EntityStatePatch compile() { return compile(null); }

        @TickThreadOnly
        public EntityStatePatch compile(@Nullable World templateWorld) {
            return NativeEntityCompiler.compile(templateWorld, entityType, nbt, customizer, warningSink);
        }

        @TickThreadOnly
        public EntityStatePatch compileOverlayFrom(Builder base) { return compileOverlayFrom(null, base); }

        @TickThreadOnly
        public EntityStatePatch compileOverlayFrom(@Nullable World templateWorld, Builder base) {
            validateSameType(base);
            Consumer<String> sink = warningSink != null ? warningSink : base.warningSink;
            return NativeEntityCompiler.compileOverlay(
                    templateWorld, entityType, base.nbt, nbt, base.customizer, customizer, sink
            );
        }

        public CompileRequest toRequest() {
            return new CompileRequest(entityType, nbt, null, customizer, null, warningSink);
        }

        public CompileRequest toOverlayRequest(Builder base) {
            validateSameType(base);
            Consumer<String> sink = warningSink != null ? warningSink : base.warningSink;
            return new CompileRequest(entityType, base.nbt, nbt, base.customizer, customizer, sink);
        }

        private void validateSameType(Builder base) {
            Objects.requireNonNull(base, "base");
            if (base.entityType != entityType) {
                throw new IllegalArgumentException("Overlay EntityType " + entityType + " does not match base " + base.entityType);
            }
        }
    }
}
