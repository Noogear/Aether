package com.aether.engine.scene;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.protocol.VirtualInteraction;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Package-private live state for a single virtual scene group tracked by {@link SceneEngine}.
 */
final class ManagedScene implements SceneHandle {

    record Pose(double x, double y, double z, float yaw, float pitch) {}

    private final SceneEngine engine;
    private final World world;
    private final UUID worldId;
    private final int[] entityIds;
    private final UUID[] entityUuids;
    private final SceneSpec[] nodes;
    private final double viewRadiusSq;

    private final ReferenceOpenHashSet<Player> viewers = new ReferenceOpenHashSet<>(8);
    private double x;
    private double y;
    private double z;
    private float yaw;
    private float pitch;
    private long chunkKey;
    private @Nullable Predicate<Player> visibilityFilter;
    private volatile boolean alive = true;

    ManagedScene(
            SceneEngine engine,
            World world,
            Pose initialPose,
            int[] entityIds,
            SceneSpec[] nodes,
            double viewRadiusBlocks
    ) {
        this.engine = engine;
        this.world = world;
        this.worldId = world.getUID();
        this.x = initialPose.x();
        this.y = initialPose.y();
        this.z = initialPose.z();
        this.yaw = initialPose.yaw();
        this.pitch = initialPose.pitch();
        this.entityIds = entityIds;
        this.entityUuids = new UUID[entityIds.length];
        for (int i = 0; i < entityIds.length; i++) {
            this.entityUuids[i] = UUID.randomUUID();
        }
        this.nodes = nodes;
        this.viewRadiusSq = viewRadiusBlocks * viewRadiusBlocks;
        this.chunkKey = PackedPos.packChunkFromBlock((int) Math.floor(x), (int) Math.floor(z));
    }

    UUID worldId() { return worldId; }
    long chunkKey() { return chunkKey; }
    int[] rawEntityIds() { return entityIds; }
    SceneSpec[] rawNodes() { return nodes; }
    ReferenceOpenHashSet<Player> rawViewers() { return viewers; }

    @Override public World world() { return world; }
    @Override public double x() { return x; }
    @Override public double y() { return y; }
    @Override public double z() { return z; }
    @Override public float yaw() { return yaw; }
    @Override public float pitch() { return pitch; }
    @Override public int nodeCount() { return nodes.length; }
    @Override public int[] entityIds() { return entityIds.clone(); }
    @Override public int viewerCount() { return viewers.size(); }
    @Override public boolean isAlive() { return alive; }

    boolean canSee(Player player) {
        if (!alive || !player.isOnline()) return false;
        double px;
        double pz;
        if (player instanceof CraftPlayer craft) {
            ServerPlayer nms = craft.getHandle();
            px = nms.getX();
            pz = nms.getZ();
        } else {
            var loc = player.getLocation();
            px = loc.getX();
            pz = loc.getZ();
        }
        double dx = px - x;
        double dz = pz - z;
        if (dx * dx + dz * dz > viewRadiusSq) return false;
        Predicate<Player> filter = this.visibilityFilter;
        return filter == null || filter.test(player);
    }

    void appendSpawnPackets(List<Packet<? super ClientGamePacketListener>> out) {
        for (int i = 0; i < nodes.length; i++) {
            SceneMetadataCodec.appendSpawnPackets(entityIds[i], entityUuids[i], x, y, z, yaw, pitch, nodes[i], out);
        }
    }

    void appendRemoveIds(IntArrayList out) {
        for (int id : entityIds) {
            out.add(id);
        }
    }

    @Override
    public void move(double nextX, double nextY, double nextZ, float nextYaw, float nextPitch) {
        if (!alive) return;
        long prevChunk = this.chunkKey;
        long nextChunk = PackedPos.packChunkFromBlock((int) Math.floor(nextX), (int) Math.floor(nextZ));
        this.x = nextX;
        this.y = nextY;
        this.z = nextZ;
        this.yaw = nextYaw;
        this.pitch = nextPitch;
        this.chunkKey = nextChunk;
        if (prevChunk != nextChunk) {
            engine.relocateScene(this, prevChunk, nextChunk);
        }
        broadcastMove();
    }

    @Override
    public void updateNode(int index, SceneSpec nextSpec) {
        Objects.requireNonNull(nextSpec, "nextSpec");
        if (!alive) return;
        if (index < 0 || index >= nodes.length) {
            throw new IndexOutOfBoundsException("Node index " + index + " out of bounds for " + nodes.length);
        }
        SceneSpec prev = nodes[index];
        if (prev.getClass() != nextSpec.getClass()) {
            throw new IllegalArgumentException("Cannot change node type from " + prev.getClass().getSimpleName());
        }
        nodes[index] = nextSpec;
        updateInteractionRoute(entityIds[index], prev.interactionHandler(), nextSpec.interactionHandler());
        broadcastNodeMetadata(index, nextSpec);
    }

    @Override
    public void setVisibilityFilter(@Nullable Predicate<Player> filter) {
        this.visibilityFilter = filter;
        if (alive) {
            engine.refreshVisibility(this);
        }
    }

    @Override
    public void close() {
        if (!alive) return;
        alive = false;
        engine.destroyScene(this);
    }

    private void updateInteractionRoute(
            int entityId,
            @Nullable Consumer<VirtualInteraction> prev,
            @Nullable Consumer<VirtualInteraction> next
    ) {
        if (prev == next) return;
        if (next != null) {
            engine.ingress().registerEntity(entityId, next);
        } else {
            engine.ingress().unregisterEntity(entityId);
        }
    }

    private void broadcastMove() {
        if (viewers.isEmpty()) return;
        List<Connection> targets = engine.packets().collectPlayConnections(viewers);
        if (targets.isEmpty()) return;
        if (nodes.length == 1) {
            engine.packets().broadcastPacket(targets,
                    SceneMetadataCodec.buildMovePacket(entityIds[0], x, y, z, yaw, pitch, nodes[0].localOffset()));
            return;
        }
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(nodes.length);
        for (int i = 0; i < nodes.length; i++) {
            batch.add(SceneMetadataCodec.buildMovePacket(entityIds[i], x, y, z, yaw, pitch, nodes[i].localOffset()));
        }
        engine.packets().broadcastAtomicBundle(targets, batch);
    }

    private void broadcastNodeMetadata(int index, SceneSpec spec) {
        if (viewers.isEmpty()) return;
        List<Connection> targets = engine.packets().collectPlayConnections(viewers);
        if (targets.isEmpty()) return;
        engine.packets().broadcastPacket(targets, SceneMetadataCodec.buildMetadataPacket(entityIds[index], spec));
    }
}
