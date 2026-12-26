package com.aether.engine.scene;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerPose;
import com.aether.engine.spatial.PlayerSpatialService;

import java.util.UUID;
import java.util.function.Consumer;

/** Feeds synthetic poses through the production observer and scans the two production spatial indices. */
public final class SpatialFixture implements AutoCloseable {
    private final UUID world = new UUID(1, 1);
    private final UUID center = new UUID(2, 1);
    private final SessionRegistry sessions = SessionRegistry.forStandalone();
    private final ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> {
        throw new AssertionError(ex);
    });
    private final ProtocolPipeline pipeline = new ProtocolPipeline(loops, sessions);
    private final PlayerSpatialService spatial = new PlayerSpatialService(pipeline);
    private final SpatialTrackAccess access = sessions.requireCapability(SpatialTrackAccess.class);
    private final SceneSpatialIndex<UUID> scenes = new SceneSpatialIndex<>();
    private final PlayerPose pose = new PlayerPose();
    private int count;
    private int step;
    private final Consumer<UUID> visitor = id -> count++;
    private final SceneSpatialIndex.BucketVisitor<UUID> scan = (key, bucket) -> {
        count += bucket.size();
        return true;
    };

    public SpatialFixture(int n) {
        int width = (int) Math.sqrt(n);
        for (int i = 0; i < n; i++) {
            int x = i % width - width / 2;
            int z = i / width - width / 2;
            UUID id = x == 0 && z == 0 ? center : new UUID(3, i);
            sessions.attachSynthetic(id, world);
            move(id, (x << 4) + 8, (z << 4) + 8);
            scenes.add(world, PackedPos.packChunk(x, z), 32.0, id);
        }
        if (nearby() != 13 || entities() != 49) throw new IllegalStateException("Wrong spatial population");
    }

    private void move(UUID id, double x, double z) {
        access.packetObserver().onPlayerPose(id, null, null, world, x, 64, z, 0, 0, true, true, false);
    }

    public double movement() {
        move(center, 8 + (++step & 1), 8);
        if (!spatial.readPose(center, pose)) throw new IllegalStateException("Lost tracked player");
        return pose.x();
    }

    public int nearby() {
        count = 0;
        spatial.forEachTrackedInRadius(world, 8, 8, 32, visitor);
        return count;
    }

    public int entities() {
        count = 0;
        scenes.forEachRingBucket(world, 0, 0, scan);
        return count;
    }

    @Override public void close() {
        spatial.close();
        pipeline.close();
        sessions.close();
        loops.close();
    }
}
