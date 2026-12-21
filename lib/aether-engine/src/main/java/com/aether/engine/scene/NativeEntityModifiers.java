package com.aether.engine.scene;

import com.aether.engine.internal.EngineInternals;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.armadillo.Armadillo;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.creaking.Creaking;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pose;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Package-private MC 26.3 native entity modifiers covering static dimension lookups and the 5
 * visual entity states not directly exposed by Paper's public {@code org.bukkit.entity.*} API.
 */
final class NativeEntityModifiers {

    private static final float BABY_DIMENSION_SCALE = 0.5F;
    private static final byte BLAZE_ON_FIRE_BIT = 0x01;

    private static final EntityDataAccessor<Byte> BLAZE_DATA_FLAGS = resolveBlazeFlagsAccessor();

    private NativeEntityModifiers() {}

    static EntityStatePatch.Dimensions defaultDimensions(EntityType entityType, boolean baby) {
        Objects.requireNonNull(entityType, "entityType");
        net.minecraft.world.entity.EntityType<?> nmsType = entityType == EntityType.PLAYER
                ? EntityTypes.PLAYER
                : EngineInternals.nmsEntityType(entityType);
        if (nmsType == null) return new EntityStatePatch.Dimensions(0.6F, 1.8F, 1.62F);
        EntityDimensions dims = nmsType.getDimensions();
        if (baby) dims = dims.scale(BABY_DIMENSION_SCALE);
        return new EntityStatePatch.Dimensions(dims.width(), dims.height(), dims.eyeHeight());
    }

    static Consumer<Entity> pose(Pose pose) {
        net.minecraft.world.entity.Pose nmsPose = NativeEntityAccessors.toNmsPose(Objects.requireNonNull(pose, "pose"));
        return entity -> {
            if (entity instanceof CraftEntity craft) craft.getHandle().setPose(nmsPose);
        };
    }

    static Consumer<Entity> livingFlags(boolean usingItem, boolean offhand, boolean spinAttack) {
        return entity -> {
            if (entity instanceof CraftEntity craft && craft.getHandle() instanceof LivingEntity living) {
                living.setLivingEntityFlag(NativeEntityAccessors.BIT_LIVING_USING, usingItem);
                living.setLivingEntityFlag(NativeEntityAccessors.BIT_LIVING_OFF_HAND, offhand);
                living.setLivingEntityFlag(NativeEntityAccessors.BIT_LIVING_SPIN_ATTACK, spinAttack);
            }
        };
    }

    static Consumer<Entity> blazeCharged(boolean charged) {
        return entity -> {
            if (entity instanceof CraftEntity craft && craft.getHandle() instanceof Blaze blaze) {
                byte current = blaze.getEntityData().get(BLAZE_DATA_FLAGS);
                byte next = charged ? (byte) (current | BLAZE_ON_FIRE_BIT) : (byte) (current & ~BLAZE_ON_FIRE_BIT);
                if (next != current) blaze.getEntityData().set(BLAZE_DATA_FLAGS, next);
            }
        };
    }

    static Consumer<Entity> creakingActive(boolean active) {
        return entity -> {
            if (entity instanceof CraftEntity craft && craft.getHandle() instanceof Creaking creaking) {
                creaking.setIsActive(active);
            }
        };
    }

    static Consumer<Entity> armadilloState(org.bukkit.entity.Armadillo.State state) {
        Armadillo.ArmadilloState nmsState = Armadillo.ArmadilloState.valueOf(
                Objects.requireNonNull(state, "state").name()
        );
        return entity -> {
            if (entity instanceof CraftEntity craft && craft.getHandle() instanceof Armadillo armadillo) {
                armadillo.switchToState(nmsState);
            }
        };
    }

    static EntityDataAccessor<Byte> blazeDataFlagsAccessor() {
        return BLAZE_DATA_FLAGS;
    }

    @SuppressWarnings("unchecked")
    private static EntityDataAccessor<Byte> resolveBlazeFlagsAccessor() {
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(Blaze.class, MethodHandles.lookup());
            VarHandle handle = lookup.findStaticVarHandle(Blaze.class, "DATA_FLAGS_ID", EntityDataAccessor.class);
            EntityDataAccessor<Byte> accessor = (EntityDataAccessor<Byte>) handle.get();
            return Objects.requireNonNull(accessor, "Blaze.DATA_FLAGS_ID");
        } catch (ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }
}
