package com.aether.engine.scene;

import com.aether.engine.particle.ParticleFx;
import net.kyori.adventure.sound.Sound;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Predicate;

/**
 * Live handle for a virtual scene group (1..N Display/Hitbox/Mob nodes) managed by {@link SceneEngine}.
 * Exposes zero NMS types; closing detaches all entities, interaction routes, and viewer state atomically.
 */
public interface SceneHandle extends AutoCloseable {

    World world();

    double x();

    double y();

    double z();

    float yaw();

    float pitch();

    float headYaw();

    int nodeCount();

    int[] entityIds();

    /** Validates an interaction against the current viewer and node visibility. */
    boolean acceptsInteraction(java.util.UUID viewer, int entityId);

    int viewerCount();

    /** Copies the current viewer ids for diagnostics and cold queries. */
    java.util.Set<java.util.UUID> viewerIds();

    boolean isAlive();

    /** Moves all nodes to the target anchor position and rotation, aligning head yaw with body yaw. */
    void move(double x, double y, double z, float yaw, float pitch);

    /** Moves all nodes with independent body yaw, pitch, and head yaw (zero redundant RotateHead when unchanged). */
    void move(double x, double y, double z, float bodyYaw, float pitch, float headYaw);

    /** Rotates head yaw independently without moving or turning the entity body. */
    void rotateHead(float headYaw);

    /** Applies an in-place metadata/equipment update to node {@code index} without respawning the entity. */
    void updateNode(int index, SceneSpec nextSpec);

    /**
     * Morphs the scene's node list in place via three-tier entity ID reuse, dispatching removals,
     * metadata diffs, and newly spawned nodes in one atomic packet batch.
     */
    void morphNodes(List<SceneSpec> nextNodes);

    /** Morphs the scene's node list in place using explicit semantic keys for deterministic reuse. */
    void morphKeyedNodes(List<SceneNodeMorpher.KeyedSpec> nextNodes);

    /** Returns the viewer culling policy active for this scene. */
    CullingPolicy cullingPolicy();

    /** Updates the viewer culling policy and immediately reconciles nearby viewers. */
    void setCullingPolicy(CullingPolicy policy);

    /**
     * Atomically applies a node update and dispatches one or more {@link SceneAction} pulses in a single
     * {@code ClientboundBundlePacket} frame (eliminates cross-frame tearing between pose/equipment change and action).
     */
    void updateAndAct(int index, SceneSpec nextSpec, SceneAction... actions);

    /** Dispatches a one-shot protocol action pulse (swing, hurt, entity event, animation, passengers) to live viewers. */
    void triggerAction(int index, SceneAction action);

    /** Dispatches an atomic bundle of one-shot protocol action pulses for node {@code index} to live viewers. */
    void triggerActions(int index, List<SceneAction> actions);

    /**
     * Persistently mounts intra-scene passenger nodes onto {@code vehicleIndex}.
     * Replayed automatically to late-joining viewers after all nodes spawn, and skips redundant
     * per-tick movement packets for mounted passengers. Passing no passengers unmounts all.
     */
    void mountNodes(int vehicleIndex, int... passengerIndices);

    /** Unmounts all persistent intra-scene passengers from {@code vehicleIndex}. */
    default void unmountNodes(int vehicleIndex) {
        mountNodes(vehicleIndex);
    }

    /**
     * Persistently mounts one or more scene nodes onto an external world entity (e.g. a real
     * {@link Player} via {@code player.getEntityId()} for head-mounted or Display shoulder pets).
     * Automatically merges with outbound vanilla {@code SetPassengers} packets, replays on viewer
     * spawn and vehicle re-tracking, skips redundant anchor position packets for mounted nodes,
     * and preserves head/body rotation updates.
     */
    void mountOnExternalEntity(int externalVehicleEntityId, int... nodeIndices);

    /** Unmounts any scene nodes previously attached via {@link #mountOnExternalEntity}. */
    void unmountFromExternalEntity();

    /** Returns the external vehicle entity ID currently hosting scene nodes, or {@code -1} if none. */
    int externalVehicleEntityId();

    /**
     * Moves a single non-mounted node (e.g. a {@link SceneSpec.HitboxNode} anchored to physics
     * coordinates while the rendered model bobs) with quantized zero-delta suppression.
     * Subsequent anchor {@code move(...)} calls leave this node untouched until {@link #resetNodeToAnchor}.
     */
    void moveNode(int index, double x, double y, double z);

    /** Re-attaches an independently moved node back to the scene's shared anchor position. */
    void resetNodeToAnchor(int index);

    /**
     * Dynamically toggles visibility of a single node within this scene group.
     * Hidden nodes emit no update/move/action packets, unregister interaction routes while hidden,
     * and atomically respawn with restored mounts and latest state when shown again.
     */
    void setNodeVisible(int index, boolean visible);

    /** Returns whether node {@code index} is currently visible to viewers of this scene. */
    boolean isNodeVisible(int index);

    /** Emits a pre-encoded particle burst strictly to this scene's current eligible viewers. */
    void emitParticle(double x, double y, double z, ParticleFx.ParticleSpec spec, ParticleFx.BurstStyle style);

    /** Emits a pre-encoded particle burst at the scene's anchor position strictly to current viewers. */
    default void emitParticle(ParticleFx.ParticleSpec spec, ParticleFx.BurstStyle style) {
        emitParticle(x(), y(), z(), spec, style);
    }

    /** Emits a pre-encoded sound effect strictly to this scene's current eligible viewers. */
    void emitSound(double x, double y, double z, Sound sound);

    /** Emits a pre-encoded sound effect at the scene's anchor position strictly to current viewers. */
    default void emitSound(Sound sound) {
        emitSound(x(), y(), z(), sound);
    }

    /**
     * Sets an optional per-player visibility predicate (e.g. private holograms or quest NPCs).
     * <p>
     * Must be thread-safe and non-blocking: evaluated both on region tick threads and on off-main
     * engine shard threads driven by Netty movement/chunk observation.
     */
    void setVisibilityFilter(@Nullable Predicate<Player> filter);

    /** Re-evaluates viewer visibility immediately (e.g. after owner vanish/spectator state changes). */
    void refreshVisibility();

    @Override
    void close();
}
