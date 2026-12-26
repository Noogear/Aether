package com.aether.engine.spatial;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.session.SessionRegistry;
import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.event.entity.EntityPoseChangeEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

final class PlayerEyeHeightTest {
    private final ResourceScope scope = new ResourceScope(error -> { throw new AssertionError(error); });
    private final SessionRegistry sessions = scope.own(SessionRegistry.forStandalone());
    private final ShardedEventLoopGroup loops = scope.own(new ShardedEventLoopGroup(
            new ShardedEventLoopGroup.Scheduler() {
                @Override public void runAsync(Runnable task) {
                    fail("Eye height must not dispatch position observers");
                }
                @Override public ResourceScope.Registration runAsyncRepeating(long delay, long period, Runnable task) {
                    return fail("Eye height must not start a clock");
                }
            }, 1, error -> { throw new AssertionError(error); }));
    private final ProtocolPipeline pipeline = scope.own(new ProtocolPipeline(loops, sessions));
    private final PlayerSpatialService spatial = scope.own(new PlayerSpatialService(pipeline, this::targetHeight, owner -> this.scale));
    private PlayerSpatialService.SpatialListener listener;
    private final PlayerPacketObserver packets = sessions.requireCapability(SpatialTrackAccess.class).packetObserver();
    private final UUID id = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final PlayerPose pose = new PlayerPose();
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private final Player player = player();
    private boolean online = true;
    private boolean valid = true;
    private boolean owningRegion;
    private float scale = 1.0F;
    private int poseReads;
    private net.minecraft.world.entity.Pose target;
    private double targetHeight = 0.4;
    private boolean reject;
    private boolean retire;
    private boolean failRead;
    private Runnable duringRead;
    private int reads;
    private double height = 1.62;

    private record Pending(Runnable tick, Runnable retire) {}

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private Player player() {
        var level = level(world);
        var scheduler = stub(EntityScheduler.class, (p, method, args) -> {
            assertEquals("run", method.getName());
            if (reject) throw new RejectedExecutionException();
            if (retire) return null;
            var task = stub(ScheduledTask.class, (t, m, a) -> null);
            @SuppressWarnings("unchecked")
            var callback = (Consumer<ScheduledTask>) args[1];
            queue.add(new Pending(() -> callback.accept(task), (Runnable) args[2]));
            return task;
        });
        return stub(Player.class, (p, method, args) -> switch (method.getName()) {
            case "getUniqueId" -> id;
            case "getWorld" -> level;
            case "isOnline" -> online;
            case "isValid" -> online && valid;
            case "getScheduler" -> scheduler;
            case "getEyeHeight" -> {
                if (failRead) throw new IllegalStateException("failed sample");
                reads++;
                double sampled = height;
                if (duringRead != null) duringRead.run();
                yield sampled;
            }
            default -> throw new AssertionError(method);
        });
    }

    @BeforeEach
    void install() {
        var manager = stub(PluginManager.class, (p, method, args) -> {
            assertEquals("registerEvents", method.getName());
            listener = assertInstanceOf(PlayerSpatialService.SpatialListener.class, args[0]);
            return null;
        });
        var server = stub(Server.class, (p, m, a) -> switch (m.getName()) {
            case "getPluginManager" -> manager;
            case "isOwnedByCurrentRegion" -> owningRegion;
            default -> throw new AssertionError(m);
        });
        var host = stub(Plugin.class, (p, m, a) -> server);
        spatial.registerEvents(host, new AetherScheduler(host, scope));
        sessions.requireCapability(SessionInternalAccess.class).prebind(id, player, null, world);
    }

    @AfterEach
    void close() {
        scope.close();
    }

    private void move(Player owner, UUID dimension) {
        packets.onPlayerPose(id, owner, null, dimension, 5, 64, 4, 0, 0, true, true, false);
    }

    private World level(UUID dimension) {
        return stub(World.class, (p, m, a) -> dimension);
    }

    private double targetHeight(Player owner, net.minecraft.world.entity.Pose next) {
        assertSame(player, owner);
        poseReads++;
        target = next;
        if (failRead) throw new IllegalStateException("failed pose sample");
        double result = targetHeight;
        if (duringRead != null) duringRead.run();
        return result;
    }

    private void changePose() {
        listener.onPoseChange(new EntityPoseChangeEvent(player, Pose.SWIMMING));
    }

    @Test
    void noSamplingWithoutDemandAndFirstOwnerCanSubscribeBeforeMovement() {
        changePose();
        packets.onScaleChanged(player, Float.NaN);
        listener.onWorldAdd(new EntityAddToWorldEvent(player, level(world)));
        assertFalse(spatial.isTracked(id));
        var tracked = spatial.trackEyeHeight(player);
        assertEquals(height, tracked.initialEyeHeight());
        assertFalse(tracked.readPose(pose));
        for (int i = 0; i < 50; i++) {
            move(player, world);
            assertTrue(tracked.readPose(pose));
            assertEquals(height, pose.eyeHeight());
        }
        tracked.close();
        changePose();
        packets.onScaleChanged(player, Float.NaN);
        packets.onPlayerWorldReset(id, player, null, world);
        listener.onWorldRemove(new EntityRemoveFromWorldEvent(player, level(world)));
        listener.onWorldAdd(new EntityAddToWorldEvent(player, level(world)));
        assertEquals(0, poseReads);
        assertEquals(1, reads);
        assertTrue(queue.isEmpty());
    }

    @Test
    void stationaryPosePublishesTheTargetImmediatelyAndInvalidatesOnlyTheHeight() {
        move(player, world);
        var untracked = spatial.snapshot(id);
        assertTrue(Double.isNaN(untracked.eyeHeight()));
        var first = spatial.trackEyeHeight(player);
        var second = spatial.trackEyeHeight(player);
        var standing = spatial.snapshot(id);
        assertEquals(height, standing.eyeHeight());
        assertEquals(height, second.initialEyeHeight());
        first.close();
        first.close();
        assertFalse(first.readPose(pose));
        changePose();
        assertEquals(net.minecraft.world.entity.Pose.SWIMMING, target);
        assertTrue(queue.isEmpty());
        assertEquals(1, reads);
        assertEquals(1, poseReads);
        assertTrue(second.readPose(pose));
        assertEquals(targetHeight, pose.eyeHeight());
        var swimming = spatial.snapshot(id);
        assertEquals(standing.poseSeq(), swimming.poseSeq());
        assertEquals(targetHeight, swimming.eyeHeight());
        assertSame(swimming, spatial.snapshot(id));
        second.close();
        assertTrue(Double.isNaN(spatial.snapshot(id).eyeHeight()));
        assertTrue(spatial.readPose(id, pose));
        assertTrue(Double.isNaN(pose.eyeHeight()));
    }

    @Test
    void releasingTheLastOwnerInvalidatesQueuedWorkEvenIfDemandReturns() {
        move(player, world);
        var old = spatial.trackEyeHeight(player);
        packets.onScaleChanged(player, Float.NaN);
        old.close();
        height = 1.3;
        var current = spatial.trackEyeHeight(player);
        assertEquals(height, current.initialEyeHeight());
        height = 1.65;
        packets.onScaleChanged(player, Float.NaN);
        queue.remove().tick.run();
        assertEquals(2, reads);
        assertTrue(current.readPose(pose));
        assertEquals(1.3, pose.eyeHeight());
        queue.remove().tick.run();
        assertEquals(3, reads);
        assertTrue(current.readPose(pose));
        assertEquals(height, pose.eyeHeight());
        current.close();
    }

    @Test
    void oldConnectionCannotRefreshOrReadTheReplacement() {
        move(player, world);
        var old = spatial.trackEyeHeight(player);
        packets.onScaleChanged(player, Float.NaN);
        var replacement = player();
        sessions.detachPlayer(id);
        sessions.requireCapability(SessionInternalAccess.class).prebind(id, replacement, null, world);
        assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
        move(replacement, world);
        height = 1.2;
        var current = spatial.trackEyeHeight(replacement);
        assertFalse(old.readPose(pose));
        old.close();
        changePose();
        listener.onWorldRemove(new EntityRemoveFromWorldEvent(player, level(world)));
        listener.onWorldAdd(new EntityAddToWorldEvent(player, level(world)));
        assertEquals(0, poseReads);
        packets.onScaleChanged(player, Float.NaN);
        queue.remove().tick.run();
        assertTrue(queue.isEmpty());
        assertEquals(2, reads);
        assertTrue(current.readPose(pose));
        assertEquals(height, pose.eyeHeight());
        sessions.detachPlayer(id);
        assertFalse(current.readPose(pose));
        assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(replacement));
        current.close();
    }

    @Test
    void respawnAndWorldTransferUseAttachmentEvenWhenTheResetPacketArrivesLate() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            for (UUID next : new UUID[]{world, UUID.randomUUID()}) {
                listener.onWorldRemove(new EntityRemoveFromWorldEvent(player, level(world)));
                valid = false;
                assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
                if (next == world) packets.onPlayerWorldReset(id, player, null, next);
                changePose();
                packets.onScaleChanged(player, Float.NaN);
                move(player, next);
                assertFalse(tracked.readPose(pose));
                assertTrue(Double.isNaN(spatial.snapshot(id).eyeHeight()));
                height += 0.5;
                valid = true;
                online = false; // Paper inserts the player back into the online list after attachment.
                listener.onWorldAdd(new EntityAddToWorldEvent(player, level(next)));
                online = true;
                if (next != world) packets.onPlayerWorldReset(id, null, null, next);
                move(player, next);
                assertTrue(tracked.readPose(pose));
                assertEquals(next, pose.worldId());
                assertEquals(height, pose.eyeHeight());
            }
            assertEquals(0, poseReads);
            assertEquals(3, reads);
            assertTrue(queue.isEmpty());
        }
    }

    @Test
    void failedInitialReadRejectedDispatchRetirementAndBadRefreshAreRetryable() {
        failRead = true;
        assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
        changePose();
        assertTrue(queue.isEmpty());
        failRead = false;
        var tracked = spatial.trackEyeHeight(player);
        reject = true;
        assertDoesNotThrow(() -> packets.onScaleChanged(player, Float.NaN));
        reject = false;
        retire = true;
        packets.onScaleChanged(player, Float.NaN);
        retire = false;
        packets.onScaleChanged(player, Float.NaN);
        var pending = queue.remove();
        pending.retire.run();
        pending.tick.run();
        packets.onScaleChanged(player, Float.NaN);
        failRead = true;
        assertThrows(IllegalStateException.class, queue.remove().tick::run);
        failRead = false;
        packets.onScaleChanged(player, Float.NaN);
        online = false;
        queue.remove().tick.run();
        assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
        online = true;
        assertEquals(1, reads);
        packets.onScaleChanged(player, Float.NaN);
        queue.remove().tick.run();
        assertEquals(2, reads);
        tracked.close();
    }

    @Test
    void shutdownInvalidatesPendingCallbacksAndStopsNewDemand() {
        var tracked = spatial.trackEyeHeight(player);
        packets.onScaleChanged(player, Float.NaN);
        spatial.close();
        queue.remove().tick.run();
        assertFalse(tracked.readPose(pose));
        assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
        assertEquals(1, reads);
        tracked.close();
    }

    @Test
    void sameWorldResetWhileSamplingNeverPublishesThePreRespawnHeight() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            packets.onScaleChanged(player, Float.NaN);
            duringRead = () -> {
                duringRead = null;
                listener.onWorldRemove(new EntityRemoveFromWorldEvent(player, level(world)));
                height = 0.8;
                packets.onPlayerWorldReset(id, player, null, world);
                listener.onWorldAdd(new EntityAddToWorldEvent(player, level(world)));
                move(player, world);
            };
            queue.remove().tick.run();
            assertTrue(tracked.readPose(pose));
            assertEquals(height, pose.eyeHeight());
            assertTrue(queue.isEmpty());
        }
    }

    @Test
    void closingAndReacquiringDuringAReadCannotPublishToNewSubscribers() {
        move(player, world);
        var old = spatial.trackEyeHeight(player);
        var replacement = new java.util.concurrent.atomic.AtomicReference<PlayerSpatialService.TrackedPose>();
        packets.onScaleChanged(player, Float.NaN);
        duringRead = () -> {
            duringRead = null;
            old.close();
            height = 0.32;
            replacement.set(spatial.trackEyeHeight(player));
        };
        queue.remove().tick.run();
        assertTrue(replacement.get().readPose(pose));
        assertEquals(height, pose.eyeHeight());
        replacement.get().close();
    }

    @Test
    void subscriptionBindsAPreviouslyAnonymousRecordAndLeavesCoarseObserversIdle() {
        packets.onPlayerPose(id, null, null, world, 5, 64, 4, 0, 0, true, true, false);
        var initial = spatial.snapshot(id);
        try (var tracked = spatial.trackEyeHeight(player);
             var observer = spatial.onPositionChanged(snapshot -> fail("Eye height is independent of position"))) {
            assertTrue(tracked.readPose(pose));
            targetHeight = 0.42;
            changePose();
            assertTrue(tracked.readPose(pose));
            assertEquals(initial.poseSeq(), pose.poseSeq());
            assertEquals(targetHeight, pose.eyeHeight());
            assertEquals(1, spatial.trackedPlayerCount());
        }
        packets.onScaleChanged(player, Float.NaN);
        assertTrue(queue.isEmpty());
    }

    @Test
    void targetPoseUsesTheSharedNativeMappingAndNeverSchedules() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            for (Pose next : Pose.values()) {
                targetHeight = 0.1 * (1 + next.ordinal());
                listener.onPoseChange(new EntityPoseChangeEvent(player, next));
                assertEquals(next.ordinal(), target.ordinal());
                assertTrue(tracked.readPose(pose));
                assertEquals(targetHeight, pose.eyeHeight());
            }
            assertEquals(1, reads);
            assertEquals(Pose.values().length, poseReads);
            assertTrue(queue.isEmpty());
        }
    }

    @Test
    void scaleBurstCoalescesAndNewPoseSupersedesTheQueuedRead() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            packets.onScaleChanged(player, Float.NaN);
            packets.onScaleChanged(player, Float.NaN);
            assertEquals(1, queue.size());
            changePose();
            queue.remove().tick.run();
            assertEquals(1, reads);
            assertTrue(tracked.readPose(pose));
            assertEquals(targetHeight, pose.eyeHeight());
            height = 0.7;
            packets.onScaleChanged(player, Float.NaN);
            packets.onScaleChanged(player, Float.NaN);
            queue.remove().tick.run();
            assertTrue(queue.isEmpty());
            assertEquals(2, reads);
            assertTrue(tracked.readPose(pose));
            assertEquals(height, pose.eyeHeight());
        }
    }

    @Test
    void scaleReadCannotOverwriteANewerPoseEvenDuringPublication() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            packets.onScaleChanged(player, Float.NaN);
            duringRead = () -> {
                duringRead = null;
                changePose();
            };
            queue.remove().tick.run();
            assertTrue(tracked.readPose(pose));
            assertEquals(targetHeight, pose.eyeHeight());
            assertTrue(queue.isEmpty());
        }
    }

    @Test
    void scaleOnOwnerRunsInlineAndRetiredOwnerCanBeRetried() {
        owningRegion = true;
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            online = false;
            packets.onScaleChanged(player, Float.NaN);
            assertEquals(1, reads);
            online = true;
            height = 2.0;
            packets.onScaleChanged(player, Float.NaN);
            assertTrue(tracked.readPose(pose));
            assertEquals(height, pose.eyeHeight());
            assertEquals(2, reads);
            assertTrue(queue.isEmpty());
        }
    }

    @Test
    void failedTargetCalculationPreservesTheLastSampleAndQueuedScaleCorrection() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            packets.onScaleChanged(player, Float.NaN);
            failRead = true;
            assertThrows(IllegalStateException.class, this::changePose);
            assertTrue(tracked.readPose(pose));
            assertEquals(height, pose.eyeHeight());
            failRead = false;
            height = 3.0;
            queue.remove().tick.run();
            assertTrue(tracked.readPose(pose));
            assertEquals(height, pose.eyeHeight());
            changePose();
            assertTrue(tracked.readPose(pose));
            assertEquals(targetHeight, pose.eyeHeight());
        }
    }

    @Test
    void failedReattachmentCannotExposeOldHeightAndRecoversOnNextPose() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            packets.onScaleChanged(player, Float.NaN);
            listener.onWorldRemove(new EntityRemoveFromWorldEvent(player, level(world)));
            failRead = true;
            assertThrows(IllegalStateException.class,
                    () -> listener.onWorldAdd(new EntityAddToWorldEvent(player, level(world))));
            queue.remove().tick.run();
            assertFalse(tracked.readPose(pose));
            failRead = false;
            changePose();
            assertTrue(tracked.readPose(pose));
            assertEquals(targetHeight, pose.eyeHeight());
        }
    }

    @Test
    void resetOnlyForClientRefreshClearsCoordinatesButKeepsEntitySample() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            changePose();
            packets.onPlayerWorldReset(id, player, null, world);
            assertFalse(tracked.readPose(pose));
            move(player, world);
            assertTrue(tracked.readPose(pose));
            assertEquals(targetHeight, pose.eyeHeight());
            assertTrue(queue.isEmpty());
            assertEquals(1, reads);
        }
    }

    @Test
    void obsoletePoseReadCannotWriteIntoReacquiredSubscription() {
        move(player, world);
        var old = spatial.trackEyeHeight(player);
        var replacement = new java.util.concurrent.atomic.AtomicReference<PlayerSpatialService.TrackedPose>();
        duringRead = () -> {
            duringRead = null;
            old.close();
            height = 1.5;
            replacement.set(spatial.trackEyeHeight(player));
        };
        changePose();
        assertTrue(replacement.get().readPose(pose));
        assertEquals(height, pose.eyeHeight());
        replacement.get().close();
        assertTrue(queue.isEmpty());
    }


    @Test
    void unmodifiedScaleResendsAreFreeAndNeverMaskActualChanges() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            packets.onScaleChanged(player, scale);
            assertTrue(queue.isEmpty());
            scale = 2.0F;
            height *= scale;
            packets.onScaleChanged(player, scale);
            queue.remove().tick.run();
            assertTrue(tracked.readPose(pose));
            assertEquals(height, pose.eyeHeight());
            packets.onScaleChanged(player, scale);
            scale = 0.5F;
            changePose();
            packets.onScaleChanged(player, scale);
            listener.onWorldRemove(new EntityRemoveFromWorldEvent(player, level(world)));
            scale = 1.0F;
            listener.onWorldAdd(new EntityAddToWorldEvent(player, level(world)));
            packets.onScaleChanged(player, scale);
            assertTrue(queue.isEmpty());
            assertEquals(3, reads);
            packets.onScaleChanged(player, Float.NaN);
            queue.remove().tick.run();
            assertEquals(4, reads);
        }
    }

    @Test
    void failedScaleReadDoesNotMarkTheNewScaleAsApplied() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            scale = 1.25F;
            packets.onScaleChanged(player, scale);
            failRead = true;
            assertThrows(IllegalStateException.class, queue.remove().tick::run);
            failRead = false;
            height *= scale;
            packets.onScaleChanged(player, scale);
            queue.remove().tick.run();
            assertTrue(tracked.readPose(pose));
            assertEquals(height, pose.eyeHeight());
        }
    }


    @Test
    void closingDuringWorldAttachmentCannotResurrectAnUntrackedSample() {
        move(player, world);
        var old = spatial.trackEyeHeight(player);
        listener.onWorldRemove(new EntityRemoveFromWorldEvent(player, level(world)));
        duringRead = old::close;
        listener.onWorldAdd(new EntityAddToWorldEvent(player, level(world)));
        duringRead = null;
        assertTrue(Double.isNaN(spatial.snapshot(id).eyeHeight()));
        height = 2.4;
        try (var current = spatial.trackEyeHeight(player)) {
            assertEquals(height, current.initialEyeHeight());
            changePose();
            assertTrue(current.readPose(pose));
            assertEquals(targetHeight, pose.eyeHeight());
        }
    }

}
