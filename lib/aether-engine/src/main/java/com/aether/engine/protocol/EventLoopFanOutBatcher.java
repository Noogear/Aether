package com.aether.engine.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.channel.EventLoop;
import io.netty.util.concurrent.FastThreadLocal;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.network.Connection;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

/**
 * Thread-local Netty {@link EventLoop} grouper coalescing high-fan-out packet writes and frame
 * flushes from {@code N} per-viewer EventLoop tasks into at most 1 task and 1 retained buffer
 * reference per distinct IO thread.
 */
final class EventLoopFanOutBatcher {

    static final int BATCH_THRESHOLD = 6;
    private static final int MAX_RETAINED_BUCKET_CAPACITY = 128;

    /** Monomorphic target operations (production loads only {@code EncodedPacketFrame.CONNECTION_OPS}). */
    interface TargetOps<T> {
        @Nullable EventLoop eventLoopOf(T target);

        void writeSingle(T target, ByteBuf payload, int[] offsets, @Nullable ByteBuf delimiter, boolean flushNow);

        void writeBorrowedOnLoop(T target, ByteBuf borrowed, int[] offsets, @Nullable ByteBuf delimiter, boolean flushNow);

        void flushSingle(T target);

        void flushOnLoop(T target);

        void onBatchWriteFailure(T target, RuntimeException failure);
    }

    /** Per-target frame-dirty marker avoiding lambda allocations on coalesced writes. */
    @FunctionalInterface
    interface DirtySink<T> {
        void markDirty(T target);
    }

    private static final FastThreadLocal<Scratch> SCRATCH = new FastThreadLocal<>() {
        @Override
        protected Scratch initialValue() {
            return new Scratch();
        }
    };

    private static final class Scratch {
        @Nullable EventLoop[] loops = new EventLoop[8];
        @SuppressWarnings("unchecked")
        @Nullable ArrayList<Object>[] buckets = (ArrayList<Object>[]) new ArrayList<?>[8];
        int groupCount;
        boolean inUse;

        boolean tryAcquire() {
            if (inUse) return false;
            inUse = true;
            groupCount = 0;
            return true;
        }

        void add(EventLoop loop, Object target) {
            for (int i = 0; i < groupCount; i++) {
                if (loops[i] == loop) {
                    ArrayList<Object> existing = buckets[i];
                    if (existing != null) existing.add(target);
                    return;
                }
            }
            if (groupCount == loops.length) grow();
            int idx = groupCount++;
            loops[idx] = loop;
            ArrayList<Object> bucket = buckets[idx];
            if (bucket == null) {
                bucket = new ArrayList<>(8);
                buckets[idx] = bucket;
            }
            bucket.add(target);
        }

        void release() {
            for (int i = 0; i < groupCount; i++) {
                loops[i] = null;
                ArrayList<Object> bucket = buckets[i];
                if (bucket != null) {
                    boolean oversized = bucket.size() > MAX_RETAINED_BUCKET_CAPACITY;
                    bucket.clear();
                    if (oversized) bucket.trimToSize();
                }
            }
            groupCount = 0;
            inUse = false;
        }

        private void grow() {
            int nextCap = loops.length * 2;
            loops = Arrays.copyOf(loops, nextCap);
            buckets = Arrays.copyOf(buckets, nextCap);
        }
    }

    private EventLoopFanOutBatcher() {}

    static <T> void dispatchWrite(
            List<T> targets,
            ByteBuf payload,
            int[] offsets,
            @Nullable ByteBuf delimiter,
            boolean flushNow,
            TargetOps<T> ops,
            @Nullable DirtySink<T> dirty
    ) {
        int count = targets.size();
        Scratch scratch = count >= BATCH_THRESHOLD ? SCRATCH.get() : null;
        if (scratch == null || !scratch.tryAcquire()) {
            for (int i = 0; i < count; i++) {
                T target = targets.get(i);
                ops.writeSingle(target, payload, offsets, delimiter, flushNow);
                if (dirty != null) dirty.markDirty(target);
            }
            return;
        }
        try {
            for (int i = 0; i < count; i++) {
                T target = targets.get(i);
                EventLoop loop = ops.eventLoopOf(target);
                if (loop != null) scratch.add(loop, target);
            }
            submitWriteGroups(scratch, payload, offsets, delimiter, flushNow, ops, dirty);
        } finally {
            scratch.release();
        }
    }

    static <T> void flushAll(Collection<T> targets, TargetOps<T> ops) {
        int count = targets.size();
        Scratch scratch = count >= BATCH_THRESHOLD ? SCRATCH.get() : null;
        if (scratch == null || !scratch.tryAcquire()) {
            for (T target : targets) ops.flushSingle(target);
            return;
        }
        try {
            for (T target : targets) {
                EventLoop loop = ops.eventLoopOf(target);
                if (loop != null) scratch.add(loop, target);
                else ops.flushSingle(target);
            }
            submitFlushGroups(scratch, ops);
        } finally {
            scratch.release();
        }
    }

    static void flushMixed(ReferenceOpenHashSet<Object> dirty, TargetOps<Connection> ops) {
        int count = dirty.size();
        Scratch scratch = count >= BATCH_THRESHOLD ? SCRATCH.get() : null;
        if (scratch == null || !scratch.tryAcquire()) {
            flushMixedDirectly(dirty, ops);
            return;
        }
        try {
            for (Object entry : dirty) {
                if (entry instanceof Connection conn) {
                    EventLoop loop = ops.eventLoopOf(conn);
                    if (loop != null) scratch.add(loop, conn);
                    else ops.flushSingle(conn);
                } else if (entry instanceof PacketTransport.TestSink sink && sink.isConnected()) {
                    sink.flush();
                }
            }
            submitFlushGroups(scratch, ops);
        } finally {
            scratch.release();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void submitWriteGroups(
            Scratch scratch,
            ByteBuf payload,
            int[] offsets,
            @Nullable ByteBuf delimiter,
            boolean flushNow,
            TargetOps<T> ops,
            @Nullable DirtySink<T> dirty
    ) {
        for (int g = 0; g < scratch.groupCount; g++) {
            EventLoop loop = scratch.loops[g];
            ArrayList<Object> bucket = scratch.buckets[g];
            if (loop == null || bucket == null || bucket.isEmpty()) continue;
            if (bucket.size() == 1) {
                T sole = (T) bucket.get(0);
                ops.writeSingle(sole, payload, offsets, delimiter, flushNow);
                if (dirty != null) dirty.markDirty(sole);
                continue;
            }
            if (loop.inEventLoop()) {
                writeBucketInline(bucket, payload, offsets, delimiter, flushNow, ops, dirty);
            } else {
                submitRemoteWriteGroup(loop, bucket, payload, offsets, delimiter, flushNow, ops, dirty);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void writeBucketInline(
            ArrayList<Object> bucket,
            ByteBuf payload,
            int[] offsets,
            @Nullable ByteBuf delimiter,
            boolean flushNow,
            TargetOps<T> ops,
            @Nullable DirtySink<T> dirty
    ) {
        for (int i = 0, n = bucket.size(); i < n; i++) {
            T target = (T) bucket.get(i);
            ops.writeBorrowedOnLoop(target, payload, offsets, delimiter, flushNow);
            if (dirty != null) dirty.markDirty(target);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void submitRemoteWriteGroup(
            EventLoop loop,
            ArrayList<Object> bucket,
            ByteBuf payload,
            int[] offsets,
            @Nullable ByteBuf delimiter,
            boolean flushNow,
            TargetOps<T> ops,
            @Nullable DirtySink<T> dirty
    ) {
        Object[] batch = bucket.toArray();
        ByteBuf groupRef = payload.retainedDuplicate();
        try {
            loop.execute(() -> writeGroupOnLoop(batch, groupRef, offsets, delimiter, flushNow, ops));
        } catch (RejectedExecutionException rejected) {
            PreEncodedPacket.safeReleaseIfRetained(groupRef);
            return;
        } catch (Throwable failure) {
            PreEncodedPacket.safeReleaseIfRetained(groupRef);
            throw failure;
        }
        if (dirty != null) {
            for (Object item : batch) dirty.markDirty((T) item);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void writeGroupOnLoop(
            Object[] batch, ByteBuf groupRef,
            int[] offsets, @Nullable ByteBuf delimiter, boolean flushNow, TargetOps<T> ops
    ) {
        try {
            for (Object item : batch) {
                T target = (T) item;
                try {
                    ops.writeBorrowedOnLoop(target, groupRef, offsets, delimiter, flushNow);
                } catch (RuntimeException failure) {
                    ops.onBatchWriteFailure(target, failure);
                }
            }
        } finally {
            PreEncodedPacket.safeReleaseIfRetained(groupRef);
        }
    }

    private static void flushMixedDirectly(ReferenceOpenHashSet<Object> dirty, TargetOps<Connection> ops) {
        for (Object entry : dirty) {
            if (entry instanceof Connection conn) {
                ops.flushSingle(conn);
            } else if (entry instanceof PacketTransport.TestSink sink && sink.isConnected()) {
                sink.flush();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void submitFlushGroups(Scratch scratch, TargetOps<T> ops) {
        for (int g = 0; g < scratch.groupCount; g++) {
            EventLoop loop = scratch.loops[g];
            ArrayList<Object> bucket = scratch.buckets[g];
            if (loop == null || bucket == null || bucket.isEmpty()) continue;
            if (bucket.size() == 1) {
                ops.flushSingle((T) bucket.get(0));
            } else if (loop.inEventLoop()) {
                for (int i = 0, n = bucket.size(); i < n; i++) ops.flushOnLoop((T) bucket.get(i));
            } else {
                submitRemoteFlushGroup(loop, bucket.toArray(), ops);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void submitRemoteFlushGroup(EventLoop loop, Object[] batch, TargetOps<T> ops) {
        try {
            loop.execute(() -> {
                for (Object item : batch) ops.flushOnLoop((T) item);
            });
        } catch (RejectedExecutionException ignored) {
            return;
        }
    }
}
