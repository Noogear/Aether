package com.aether.engine.internal;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import io.papermc.paper.adventure.PaperAdventure;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import org.bukkit.Particle;
import org.bukkit.craftbukkit.CraftParticle;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Stateless Bukkit/NMS lookup and conversion helpers shared across sibling
 * {@code lib:aether-engine} packages so internal native types never appear in public signatures.
 */
@ThreadSafe
public final class EngineInternals {

    private static final AtomicReferenceArray<@Nullable EntityType<?>> ENTITY_TYPE_CACHE =
            new AtomicReferenceArray<>(org.bukkit.entity.EntityType.values().length);
    private static final AtomicReferenceArray<@Nullable ParticleOptions> SIMPLE_PARTICLE_CACHE =
            new AtomicReferenceArray<>(Particle.values().length);

    private EngineInternals() {}

    /** Maps the target Paper pose, including SNEAKING, to its native counterpart. */
    public static Pose toNmsPose(org.bukkit.entity.Pose pose) {
        return switch (pose) {
            case STANDING -> Pose.STANDING;
            case FALL_FLYING -> Pose.FALL_FLYING;
            case SLEEPING -> Pose.SLEEPING;
            case SWIMMING -> Pose.SWIMMING;
            case SPIN_ATTACK -> Pose.SPIN_ATTACK;
            case SNEAKING -> Pose.CROUCHING;
            case LONG_JUMPING -> Pose.LONG_JUMPING;
            case DYING -> Pose.DYING;
            case CROAKING -> Pose.CROAKING;
            case USING_TONGUE -> Pose.USING_TONGUE;
            case SITTING -> Pose.SITTING;
            case ROARING -> Pose.ROARING;
            case SNIFFING -> Pose.SNIFFING;
            case EMERGING -> Pose.EMERGING;
            case DIGGING -> Pose.DIGGING;
            case SLIDING -> Pose.SLIDING;
            case SHOOTING -> Pose.SHOOTING;
            case INHALING -> Pose.INHALING;
        };
    }

    /** Shared ordinal-indexed Bukkit-to-NMS {@link EntityType} resolver. */
    public static @Nullable EntityType<?> nmsEntityType(org.bukkit.entity.EntityType bukkitType) {
        int ord = bukkitType.ordinal();
        EntityType<?> cached = ENTITY_TYPE_CACHE.get(ord);
        if (cached != null) return cached;
        EntityType<?> resolved = BuiltInRegistries.ENTITY_TYPE.getValue(PaperAdventure.asVanilla(bukkitType.key()));
        if (resolved != null) ENTITY_TYPE_CACHE.set(ord, resolved);
        return resolved;
    }

    /** Direct read-only NMS unwrap when {@code stack} is a {@link CraftItemStack}. */
    public static ItemStack unwrapNmsItem(org.bukkit.inventory.ItemStack stack) {
        if (stack.isEmpty()) return ItemStack.EMPTY;
        if (stack instanceof CraftItemStack) return CraftItemStack.unwrap(stack);
        return org.bukkit.Bukkit.getServer() != null ? CraftItemStack.asNMSCopy(stack) : ItemStack.EMPTY;
    }

    /** Detached NMS copy (or {@link ItemStack#EMPTY} when null/empty). */
    public static ItemStack toNmsCopy(org.bukkit.inventory.@Nullable ItemStack stack) {
        return (stack == null || stack.isEmpty()) ? ItemStack.EMPTY : CraftItemStack.asNMSCopy(stack);
    }

    /** Detached Bukkit copy (or {@code null} when empty). */
    public static org.bukkit.inventory.@Nullable ItemStack toBukkitCopyOrNull(ItemStack nms) {
        return nms.isEmpty() ? null : CraftItemStack.asBukkitCopy(nms);
    }

    /** Resolves Bukkit {@link Particle} and optional data to NMS {@link ParticleOptions} using an ordinal cache for data-less types. */
    public static ParticleOptions nmsParticleOptions(Particle particle, @Nullable Object data) {
        if (data == null && particle.getDataType() == Void.class) {
            int ord = particle.ordinal();
            ParticleOptions hit = SIMPLE_PARTICLE_CACHE.get(ord);
            if (hit != null) return hit;
            ParticleType<?> nmsType = BuiltInRegistries.PARTICLE_TYPE.getValue(PaperAdventure.asVanilla(particle.key()));
            if (nmsType instanceof SimpleParticleType simple) {
                SIMPLE_PARTICLE_CACHE.set(ord, simple);
                return simple;
            }
        }
        return CraftParticle.createParticleParam(particle, data);
    }

    /** Builds a single {@link ClientboundLevelParticlesPacket} from pre-resolved NMS options. */
    public static ClientboundLevelParticlesPacket buildParticlePacket(
            double x, double y, double z, ParticleOptions options, boolean longDist,
            float spreadX, float spreadY, float spreadZ, float speed, int count
    ) {
        return new ClientboundLevelParticlesPacket(
                options, longDist, false, x, y, z, spreadX, spreadY, spreadZ, speed, count
        );
    }

    /** Ensures {@code stack} is backed by a {@link CraftItemStack} mirror so native component mutations apply in-place. */
    public static org.bukkit.inventory.ItemStack ensureCraftStack(org.bukkit.inventory.ItemStack stack) {
        return stack instanceof CraftItemStack ? stack : CraftItemStack.asBukkitMirror(CraftItemStack.asNMSCopy(stack));
    }
}
