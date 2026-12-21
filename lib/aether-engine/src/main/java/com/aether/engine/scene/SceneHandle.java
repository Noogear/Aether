package com.aether.engine.scene;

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

    int viewerCount();

    boolean isAlive();

    /** Moves all nodes to the target anchor position and rotation, aligning head yaw with body yaw. */
    void move(double x, double y, double z, float yaw, float pitch);

    /** Moves all nodes with independent body yaw, pitch, and head yaw (zero redundant RotateHead when unchanged). */
    void move(double x, double y, double z, float bodyYaw, float pitch, float headYaw);

    /** Rotates head yaw independently without moving or turning the entity body (zero-allocation single packet). */
    void rotateHead(float headYaw);

    /** Applies an in-place metadata/equipment update to node {@code index} without respawning the entity. */
    void updateNode(int index, SceneSpec nextSpec);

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
     * Sets an optional per-player visibility predicate (e.g. private holograms or quest NPCs).
     * <p>
     * Must be thread-safe and non-blocking: evaluated both on region tick threads and on off-main
     * engine shard threads driven by Netty movement/chunk observation.
     */
    void setVisibilityFilter(@Nullable Predicate<Player> filter);

    @Override
    void close();
}
