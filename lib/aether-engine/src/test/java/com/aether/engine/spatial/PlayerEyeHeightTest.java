package com.aether.engine.spatial;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionRegistry;
import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket.AttributeSnapshot;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.event.entity.EntityPoseChangeEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.AbstractCollection;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static net.minecraft.world.entity.ai.attributes.AttributeModifier.Operation.*;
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
    private final PlayerSpatialService spatial = scope.own(new PlayerSpatialService(pipeline, this::dimensions, this::scale));
    private final PlayerPacketObserver packets = sessions.requireCapability(SpatialTrackAccess.class).packetObserver();
    private final SessionInternalAccess internal = sessions.requireCapability(SessionInternalAccess.class);
    private final UUID id = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final PlayerPose pose = new PlayerPose();
    private final Thread region = Thread.currentThread();
    private final Player player = player();
    private PlayerSpatialService.SpatialListener listener;
    private boolean online = true;
    private boolean valid = true;
    private float liveScale = 1;
    private int reads;
    private int scaleReads;
    private net.minecraft.world.entity.Pose target;
    private EntityDimensions current = EntityDimensions.scalable(0.6F, 1.8F).withEyeHeight(1.62F);
    private final EntityDimensions swimming = EntityDimensions.scalable(0.6F, 0.6F).withEyeHeight(0.4F);
    private final EntityDimensions sleeping = EntityDimensions.fixed(0.2F, 0.2F).withEyeHeight(0.2F);
    private Runnable duringRead;
    private boolean failRead;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private Player player() {
        var level = level(world);
        return stub(Player.class, (p, method, args) -> {
            assertSame(region, Thread.currentThread(), "packet must not access Bukkit");
            return switch (method.getName()) {
                case "getUniqueId" -> id;
                case "getWorld" -> level;
                case "isOnline" -> online;
                case "isValid" -> online && valid;
                default -> throw new AssertionError(method);
            };
        });
    }

    @BeforeEach
    void install() {
        var manager = stub(PluginManager.class, (p, method, args) -> {
            assertEquals("registerEvents", method.getName());
            listener = assertInstanceOf(PlayerSpatialService.SpatialListener.class, args[0]);
            return null;
        });
        var server = stub(Server.class, (p, method, args) -> {
            assertEquals("getPluginManager", method.getName());
            return manager;
        });
        spatial.registerEvents(stub(Plugin.class, (p, m, a) -> server));
        internal.prebind(id, player, null, world);
    }

    @AfterEach
    void close() {
        scope.close();
    }

    private World level(UUID dimension) {
        return stub(World.class, (p, m, a) -> dimension);
    }

    private void move(Player owner, UUID dimension) {
        packets.onPlayerPose(id, owner, null, dimension, 5, 64, 4, 0, 0, true, true, false);
    }

    private void remove(UUID previous) {
        listener.onWorldRemove(new EntityRemoveFromWorldEvent(player, level(previous)));
    }

    private void attach(UUID next) {
        listener.onWorldAdd(new EntityAddToWorldEvent(player, level(next)));
    }

    private void change(Pose next) {
        listener.onPoseChange(new EntityPoseChangeEvent(player, next));
    }

    private EntityDimensions dimensions(Player owner, net.minecraft.world.entity.Pose next) {
        assertSame(region, Thread.currentThread());
        reads++;
        target = next;
        if (failRead) throw new IllegalStateException("failed dimension sample");
        if (next == net.minecraft.world.entity.Pose.SWIMMING) return swimming;
        if (next == net.minecraft.world.entity.Pose.SLEEPING) return sleeping;
        return current;
    }

    private double scale(Player owner) {
        assertSame(region, Thread.currentThread());
        scaleReads++;
        var sample = liveScale;
        if (duringRead != null) {
            var action = duringRead;
            duringRead = null;
            action.run();
        }
        return sample;
    }

    private static AttributeModifier modifier(String name, double value, AttributeModifier.Operation operation) {
        return new AttributeModifier(Identifier.parse("test:" + name), value, operation);
    }

    private void send(AttributeSnapshot update) {
        packets.onPlayerScale(id, player, null, update);
    }

    private void send(double base) {
        send(new AttributeSnapshot(Attributes.SCALE, base, List.of()));
    }

    private void expect(PlayerSpatialService.TrackedPose tracked, EntityDimensions base, float scale) {
        assertTrue(tracked.readPose(pose));
        assertEquals(base.scale(scale).eyeHeight(), pose.eyeHeight());
        assertEquals(pose.eyeHeight(), spatial.snapshot(id).eyeHeight());
    }

    @Test
    void noWorkWithoutDemandAndNoSchedulerOrMovementRequiredForInitialSample() {
        change(Pose.SWIMMING);
        send(2);
        attach(world);
        assertFalse(spatial.isTracked(id));
        liveScale = 1.25F;
        var tracked = spatial.trackEyeHeight(player);
        assertEquals(current.scale(liveScale).eyeHeight(), tracked.initialEyeHeight());
        assertFalse(tracked.readPose(pose));
        send(2);
        for (int i = 0; i < 50; i++) {
            move(player, world);
            expect(tracked, current, 2);
        }
        tracked.close();
        change(Pose.SWIMMING);
        send(new AttributeSnapshot(Attributes.SCALE, 1, null));
        remove(world);
        packets.onPlayerWorldReset(id, player, null, world);
        attach(world);
        assertEquals(1, reads);
        assertEquals(1, scaleReads);
        assertNull(spatial.snapshot(id));
        move(player, world);
        assertTrue(Double.isNaN(spatial.snapshot(id).eyeHeight()));
    }

    @Test
    void stationaryChangesShareOneSampleAndDoNotPublishMovement() {
        move(null, world);
        var initial = spatial.snapshot(id);
        assertTrue(Double.isNaN(initial.eyeHeight()));
        var first = spatial.trackEyeHeight(player);
        try (var second = spatial.trackEyeHeight(player);
             var observer = spatial.onChunkChanged((pid, wid, cx, cz) -> fail("height is independent of movement"))) {
            assertEquals(first.initialEyeHeight(), second.initialEyeHeight());
            assertEquals(1, reads);
            first.close();
            first.close();
            assertFalse(first.readPose(pose));
            for (Pose next : Pose.values()) {
                change(next);
                assertEquals(next.ordinal(), target.ordinal());
            }
            change(Pose.SWIMMING);
            expect(second, swimming, 1);
            send(2);
            expect(second, swimming, 2);
            var changed = spatial.snapshot(id);
            send(2);
            assertSame(changed, spatial.snapshot(id));
            assertEquals(initial.poseSeq(), changed.poseSeq());
            assertEquals(2 + Pose.values().length, reads);
        }
        assertTrue(spatial.readPose(id, pose));
        assertTrue(Double.isNaN(pose.eyeHeight()));
        assertTrue(Double.isNaN(spatial.snapshot(id).eyeHeight()));
    }

    @Test
    void nativeAttributeSnapshotMatchesMixedOperationsResendsClampsAndModifierRemoval() {
        move(player, world);
        var source = new AttributeInstance(Attributes.SCALE, ignored -> {});
        source.addTransientModifier(modifier("plus", 0.5, ADD_VALUE));
        source.addTransientModifier(modifier("base", 0.25, ADD_MULTIPLIED_BASE));
        source.addTransientModifier(modifier("total", 1, ADD_MULTIPLIED_TOTAL));
        try (var tracked = spatial.trackEyeHeight(player)) {
            for (double base : new double[]{1, 50, -2, Double.NaN, 1}) {
                source.setBaseValue(base);
                var update = new ClientboundUpdateAttributesPacket(91, List.of(source)).getValues().getFirst();
                float expected = (float) source.getValue();
                source.setBaseValue(0.75);
                send(update);
                expect(tracked, current, expected);
            }
            for (double base : new double[]{1, -1, 17, Double.NaN, Double.POSITIVE_INFINITY, 1.5}) {
                send(base);
                expect(tracked, current, (float) Attributes.SCALE.value().sanitizeValue(base));
            }
            assertEquals(1, scaleReads);
            assertEquals(1, reads);
        }
    }

    @Test
    void fixedDimensionsStayFixedAndFollowingPoseUsesLiveScale() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            change(Pose.SLEEPING);
            send(3);
            expect(tracked, sleeping, 3);
            liveScale = 3;
            change(Pose.SWIMMING);
            expect(tracked, swimming, 3);
            liveScale = 0.5F;
            change(Pose.STANDING);
            expect(tracked, current, liveScale);
        }
    }

    @Test
    void malformedModifiersNeverPublishPartialStateOrPoisonFollowingPackets() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            send(2);
            var duplicate = modifier("duplicate", 5, ADD_VALUE);
            var bad = new AttributeSnapshot(Attributes.SCALE, 3, List.of(duplicate, duplicate));
            assertDoesNotThrow(() -> send(bad));
            expect(tracked, current, 2);
            send(3);
            expect(tracked, current, 3);
        }
    }

    @Test
    void respawnAndDimensionTransferRejectOldPacketsUntilTheCorrectReset() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            for (UUID next : new UUID[]{world, UUID.randomUUID()}) {
                remove(world);
                valid = false;
                assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
                change(Pose.SWIMMING);
                send(9);
                assertFalse(tracked.readPose(pose));
                valid = true;
                online = false; // Paper re-adds the online player after attachment.
                liveScale += 0.25F;
                attach(next);
                online = true;
                send(7);
                assertFalse(tracked.readPose(pose));
                assertTrue(Double.isNaN(spatial.snapshot(id).eyeHeight()));
                packets.onPlayerWorldReset(id, null, null, next);
                assertFalse(tracked.readPose(pose));
                move(player, next);
                expect(tracked, current, liveScale);
                assertEquals(next, pose.worldId());
                send(2);
                expect(tracked, current, 2);
            }
            assertEquals(3, reads);
        }
    }

    @Test
    void resetBeforeRemovalOrBetweenWorldEventsDoesNotBlockFutureUpdates() {
        move(player, world);
        var other = UUID.randomUUID();
        try (var tracked = spatial.trackEyeHeight(player)) {
            packets.onPlayerWorldReset(id, player, null, other);
            remove(world);
            current = swimming;
            attach(other);
            move(player, other);
            send(2);
            expect(tracked, swimming, 2);
            remove(other);
            packets.onPlayerWorldReset(id, player, null, other);
            send(8);
            attach(other);
            move(player, other);
            expect(tracked, swimming, 1);
            send(3);
            expect(tracked, swimming, 3);
        }
    }

    @Test
    void backToBackTransfersRemainFencedAcrossLastCloseAndNewDemand() {
        move(player, world);
        var old = spatial.trackEyeHeight(player);
        var other = UUID.randomUUID();
        remove(world);
        attach(other);
        old.close();
        remove(other);
        attach(world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            assertEquals(current.eyeHeight(), tracked.initialEyeHeight());
            assertFalse(tracked.readPose(pose));
            packets.onPlayerWorldReset(id, player, null, other);
            move(player, other);
            send(7);
            assertFalse(tracked.readPose(pose));
            packets.onPlayerWorldReset(id, player, null, world);
            move(player, world);
            expect(tracked, current, 1);
            send(3);
            expect(tracked, current, 3);
        }
    }

    @Test
    void clientOnlyWorldRefreshClearsCoordinatesAndKeepsDimensions() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            change(Pose.SWIMMING);
            send(1.5);
            packets.onPlayerWorldReset(id, player, null, world);
            assertFalse(tracked.readPose(pose));
            move(player, world);
            expect(tracked, swimming, 1.5F);
            assertEquals(2, reads);
        }
    }

    @Test
    void failedSamplesPreserveOnlyLiveStateAndRetryWithoutLeakingReaders() {
        move(player, world);
        online = false;
        assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
        online = true;
        failRead = true;
        assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
        change(Pose.SWIMMING);
        failRead = false;
        try (var tracked = spatial.trackEyeHeight(player)) {
            send(2);
            failRead = true;
            assertThrows(IllegalStateException.class, () -> change(Pose.SWIMMING));
            expect(tracked, current, 2);
            remove(world);
            packets.onPlayerWorldReset(id, player, null, world);
            assertThrows(IllegalStateException.class, () -> attach(world));
            move(player, world);
            send(3);
            assertFalse(tracked.readPose(pose));
            failRead = false;
            change(Pose.SWIMMING);
            expect(tracked, swimming, 1);
        }
        assertTrue(Double.isNaN(spatial.snapshot(id).eyeHeight()));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "event did not reach the ordering barrier");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private void duringPacket(Runnable later) throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var modifiers = new AbstractCollection<AttributeModifier>() {
            @Override public int size() { return 1; }
            @Override public Iterator<AttributeModifier> iterator() {
                started.countDown();
                await(resume);
                return List.of(modifier("plus", 1, ADD_VALUE)).iterator();
            }
        };
        var task = new FutureTask<Void>(() -> send(new AttributeSnapshot(Attributes.SCALE, 4, modifiers)), null);
        Thread.ofPlatform().start(task);
        try {
            await(started);
            later.run();
        } finally {
            resume.countDown();
            task.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void lateAttributeCalculationCannotUndoANewerPoseOrAnEqualScaleResend() throws Exception {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            liveScale = 2;
            duringPacket(() -> change(Pose.SWIMMING));
            expect(tracked, swimming, 2);
            duringPacket(() -> send(2));
            expect(tracked, swimming, 2);
            duringPacket(() -> send(3));
            expect(tracked, swimming, 3);
        }
    }

    private void runPacketThread(double base) {
        var task = new FutureTask<Void>(() -> send(base), null);
        Thread.ofPlatform().start(task);
        try {
            task.get(5, TimeUnit.SECONDS);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    @Test
    void packetDuringPoseOrAttachmentRetainsItsScaleAndUsesNewDimensions() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            duringRead = () -> runPacketThread(3);
            change(Pose.SWIMMING);
            expect(tracked, swimming, 3);
            remove(world);
            packets.onPlayerWorldReset(id, player, null, world);
            duringRead = () -> runPacketThread(2);
            attach(world);
            move(player, world);
            expect(tracked, current, 2);
            duringRead = () -> change(Pose.SLEEPING);
            change(Pose.SWIMMING);
            expect(tracked, sleeping, 1);
        }
    }

    @Test
    void latePacketCannotWriteThroughRespawnOrResubscription() throws Exception {
        move(player, world);
        var old = spatial.trackEyeHeight(player);
        duringPacket(() -> {
            remove(world);
            packets.onPlayerWorldReset(id, player, null, world);
            liveScale = 3;
            attach(world);
            move(player, world);
        });
        expect(old, current, 3);
        var replacement = new AtomicReference<PlayerSpatialService.TrackedPose>();
        duringPacket(() -> {
            old.close();
            liveScale = 2;
            replacement.set(spatial.trackEyeHeight(player));
        });
        assertFalse(old.readPose(pose));
        expect(replacement.get(), current, 2);
        replacement.get().close();
    }

    @Test
    void latePoseOrWorldReadCannotRestoreAReleasedSample() {
        move(player, world);
        var old = spatial.trackEyeHeight(player);
        var replacement = new AtomicReference<PlayerSpatialService.TrackedPose>();
        duringRead = () -> {
            old.close();
            liveScale = 2;
            replacement.set(spatial.trackEyeHeight(player));
        };
        change(Pose.SWIMMING);
        expect(replacement.get(), current, 2);
        remove(world);
        packets.onPlayerWorldReset(id, player, null, world);
        duringRead = replacement.get()::close;
        attach(world);
        move(player, world);
        assertTrue(Double.isNaN(spatial.snapshot(id).eyeHeight()));
    }

    @Test
    void delayedEventsFromOldPlayerOrConnectionCannotTouchAReplacement() throws Exception {
        move(player, world);
        var old = spatial.trackEyeHeight(player);
        var replacement = player();
        duringPacket(() -> {
            sessions.detachPlayer(id);
            internal.prebind(id, replacement, null, world);
            move(replacement, world);
        });
        assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
        assertFalse(old.readPose(pose));
        old.close();
        try (var tracked = spatial.trackEyeHeight(replacement)) {
            change(Pose.SWIMMING);
            remove(world);
            attach(world);
            send(3);
            assertFalse(sessions.find(id).matches(replacement, new Object()));
            packets.onPlayerScale(UUID.randomUUID(), replacement, null, new AttributeSnapshot(Attributes.SCALE, 4, List.of()));
            expect(tracked, current, 1);
            assertEquals(2, reads);
            sessions.detachPlayer(id);
            assertFalse(tracked.readPose(pose));
            assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(replacement));
        }
    }

    @Test
    void shutdownInvalidatesInflightPacketsAndStopsNewDemand() throws Exception {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            duringPacket(spatial::close);
            send(2);
            assertFalse(tracked.readPose(pose));
            assertThrows(IllegalStateException.class, () -> spatial.trackEyeHeight(player));
        }
    }

    @Test
    void earlySameWorldRespawnDoesNotConsumeTheNextRespawn() {
        move(player, world);
        try (var tracked = spatial.trackEyeHeight(player)) {
            packets.onPlayerWorldReset(id, player, null, world);
            packets.onPlayerInput(id, null, (byte) 1, true);
            remove(world);
            attach(world);
            move(player, world);
            send(2);
            expect(tracked, current, 2);
            packets.onPlayerWorldReset(id, player, null, world);
            move(player, world);
            remove(world);
            attach(world);
            assertFalse(tracked.readPose(pose));
            packets.onPlayerWorldReset(id, player, null, world);
            move(player, world);
            send(3);
            expect(tracked, current, 3);
        }
    }
}
