package com.aether.engine.world.chunk;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.Iterator;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Consumer;

/**
 * Package-private primitive-long table isolating Leafpile's {@code ConcurrentChainedLong2ObjectHashTable}
 * so non-native test and benchmark classpaths fall back to a fastutil + {@link StampedLock} map.
 */
interface LongChunkTable<V> {

    @Nullable V get(long key);

    @Nullable V putIfAbsent(long key, V value);

    @Nullable V remove(long key);

    boolean remove(long key, V expected);

    int size();

    void forEachValue(Consumer<V> visitor);

    void clear();

    static <V> LongChunkTable<V> create() {
        return Availability.NATIVE ? new NativeImpl<>() : new FallbackImpl<>();
    }

    final class Availability {
        static final boolean NATIVE = detectNative();

        private Availability() {}

        private static boolean detectNative() {
            try {
                return NativeImpl.available();
            } catch (LinkageError ignored) {
                return false;
            }
        }
    }

    final class NativeImpl<V> implements LongChunkTable<V> {
        private final ConcurrentChainedLong2ObjectHashTable<V> table = new ConcurrentChainedLong2ObjectHashTable<>();

        static boolean available() {
            return ConcurrentChainedLong2ObjectHashTable.class != null;
        }

        @Override
        public @Nullable V get(long key) {
            return table.get(key);
        }

        @Override
        public @Nullable V putIfAbsent(long key, V value) {
            return table.putIfAbsent(key, value);
        }

        @Override
        public @Nullable V remove(long key) {
            return table.remove(key);
        }

        @Override
        public boolean remove(long key, V expected) {
            return table.remove(key, expected) == expected;
        }

        @Override
        public int size() {
            return table.size();
        }

        @Override
        public void forEachValue(Consumer<V> visitor) {
            Iterator<V> it = table.valueIterator();
            while (it.hasNext()) {
                V value = it.next();
                if (value != null) {
                    visitor.accept(value);
                }
            }
        }

        @Override
        public void clear() {
            table.clear();
        }
    }

    final class FallbackImpl<V> implements LongChunkTable<V> {
        private final Long2ObjectOpenHashMap<V> map = new Long2ObjectOpenHashMap<>();
        private final StampedLock lock = new StampedLock();

        @Override
        public @Nullable V get(long key) {
            long stamp = lock.readLock();
            try {
                return map.get(key);
            } finally {
                lock.unlockRead(stamp);
            }
        }

        @Override
        public @Nullable V putIfAbsent(long key, V value) {
            long stamp = lock.writeLock();
            try {
                return map.putIfAbsent(key, value);
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        @Override
        public @Nullable V remove(long key) {
            long stamp = lock.writeLock();
            try {
                return map.remove(key);
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        @Override
        public boolean remove(long key, V expected) {
            long stamp = lock.writeLock();
            try {
                V current = map.get(key);
                if (current == expected) {
                    map.remove(key);
                    return true;
                }
                return false;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        @Override
        public int size() {
            long stamp = lock.readLock();
            try {
                return map.size();
            } finally {
                lock.unlockRead(stamp);
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public void forEachValue(Consumer<V> visitor) {
            Object[] snapshot;
            long stamp = lock.readLock();
            try {
                snapshot = map.isEmpty() ? null : map.values().toArray();
            } finally {
                lock.unlockRead(stamp);
            }
            if (snapshot == null) {
                return;
            }
            for (Object entry : snapshot) {
                if (entry != null) {
                    visitor.accept((V) entry);
                }
            }
        }

        @Override
        public void clear() {
            long stamp = lock.writeLock();
            try {
                map.clear();
            } finally {
                lock.unlockWrite(stamp);
            }
        }
    }
}
