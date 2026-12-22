package com.aether.engine.internal;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.papermc.paper.adventure.PaperAdventure;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import org.bukkit.Particle;
import org.bukkit.craftbukkit.CraftParticle;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;

/**
 * Engine-internal capability registry and shared Bukkit/NMS lookup helpers preventing
 * {@code com.aether.engine.internal.*} types from ever appearing in public {@code aether-engine}
 * API signatures, while eliminating duplicated NMS conversion caches across sibling packages.
 */
@ThreadSafe
public final class EngineInternals {

    private static final Cache<Object, NativePacketAccess> PACKET_BRIDGES =
            Caffeine.newBuilder().weakKeys().build();
    private static final Cache<Object, SpatialTrackAccess> SPATIAL_BRIDGES =
            Caffeine.newBuilder().weakKeys().build();
    private static final Cache<Object, Consumer<@Nullable PlayerPacketObserver>> INGRESS_BINDERS =
            Caffeine.newBuilder().weakKeys().build();
    private static final Cache<Object, ExternalMountAccess> EXTERNAL_MOUNTS =
            Caffeine.newBuilder().weakKeys().build();
    private static final AtomicReferenceArray<@Nullable EntityType<?>> ENTITY_TYPE_CACHE =
            new AtomicReferenceArray<>(org.bukkit.entity.EntityType.values().length);
    private static final AtomicReferenceArray<@Nullable ParticleOptions> SIMPLE_PARTICLE_CACHE =
            new AtomicReferenceArray<>(Particle.values().length);
    private static final Cache<Object, ParticleOptions> DATA_PARTICLE_CACHE =
            Caffeine.newBuilder().weakKeys().maximumSize(2_048).build();

    private EngineInternals() {}

    public static void registerPackets(Object transport, NativePacketAccess access) {
        PACKET_BRIDGES.put(Objects.requireNonNull(transport, "transport"), Objects.requireNonNull(access, "access"));
    }

    public static NativePacketAccess packetsOf(Object transport) {
        NativePacketAccess access = PACKET_BRIDGES.getIfPresent(Objects.requireNonNull(transport, "transport"));
        if (access == null) throw new IllegalStateException("PacketTransport internal bridge not registered");
        return access;
    }

    public static void registerSpatial(Object spatialService, SpatialTrackAccess access) {
        SPATIAL_BRIDGES.put(Objects.requireNonNull(spatialService, "spatialService"), Objects.requireNonNull(access, "access"));
    }

    public static SpatialTrackAccess spatialOf(Object spatialService) {
        SpatialTrackAccess access = SPATIAL_BRIDGES.getIfPresent(Objects.requireNonNull(spatialService, "spatialService"));
        if (access == null) throw new IllegalStateException("PlayerSpatialService internal bridge not registered");
        return access;
    }

    public static void registerIngressBinder(Object ingress, Consumer<@Nullable PlayerPacketObserver> binder) {
        INGRESS_BINDERS.put(Objects.requireNonNull(ingress, "ingress"), Objects.requireNonNull(binder, "binder"));
    }

    public static void attachPacketObserver(Object ingress, @Nullable PlayerPacketObserver observer) {
        Consumer<@Nullable PlayerPacketObserver> binder = INGRESS_BINDERS.getIfPresent(Objects.requireNonNull(ingress, "ingress"));
        if (binder == null) throw new IllegalStateException("ProtocolIngress observer binder not registered");
        binder.accept(observer);
    }

    public static void registerExternalMounts(Object ingress, ExternalMountAccess access) {
        EXTERNAL_MOUNTS.put(Objects.requireNonNull(ingress, "ingress"), Objects.requireNonNull(access, "access"));
    }

    public static ExternalMountAccess externalMountsOf(Object ingress) {
        ExternalMountAccess access = EXTERNAL_MOUNTS.getIfPresent(Objects.requireNonNull(ingress, "ingress"));
        if (access == null) throw new IllegalStateException("ProtocolIngress external mount bridge not registered");
        return access;
    }

    /** Shared O(1) ordinal-indexed Bukkit-to-NMS {@link EntityType} resolver. */
    public static @Nullable EntityType<?> nmsEntityType(org.bukkit.entity.EntityType bukkitType) {
        int ord = bukkitType.ordinal();
        EntityType<?> cached = ENTITY_TYPE_CACHE.get(ord);
        if (cached != null) return cached;
        EntityType<?> resolved = BuiltInRegistries.ENTITY_TYPE.getValue(PaperAdventure.asVanilla(bukkitType.key()));
        if (resolved != null) ENTITY_TYPE_CACHE.set(ord, resolved);
        return resolved;
    }

    /** Direct read-only NMS unwrap when {@code stack} is a {@link CraftItemStack}. */
    public static ItemStack unwrapNmsItem(org.bukkit.inventory.@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) return ItemStack.EMPTY;
        return stack instanceof CraftItemStack ? CraftItemStack.unwrap(stack) : CraftItemStack.asNMSCopy(stack);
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

    /** Resolves Bukkit {@link Particle} and optional data to NMS {@link ParticleOptions}, sharing a weak-key cache for data-bearing specs. */
    public static ParticleOptions cachedParticleOptions(Object cacheKey, Particle particle, @Nullable Object data) {
        if (data == null && particle.getDataType() == Void.class) {
            return nmsParticleOptions(particle, null);
        }
        ParticleOptions hit = DATA_PARTICLE_CACHE.getIfPresent(cacheKey);
        if (hit != null) return hit;
        ParticleOptions resolved = CraftParticle.createParticleParam(particle, data);
        DATA_PARTICLE_CACHE.put(cacheKey, resolved);
        return resolved;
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
