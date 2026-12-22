package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;

import java.util.concurrent.locks.ReentrantLock;

/**
 * Package-private per-world chunk scan radius histogram tracked by {@link SceneTracker}.
 * Maintains the active maximum scan chunk radius across all spawned scenes in a world.
 */
@ThreadSafe
final class SceneRadiusHistogram {

    static final int DEFAULT_SCAN_CHUNK_RADIUS = 3;
    static final int MAX_SCAN_CHUNK_RADIUS = 10;

    private final ReentrantLock lock = new ReentrantLock();
    private final int[] counts = new int[MAX_SCAN_CHUNK_RADIUS + 1];
    private volatile int maxRadius = DEFAULT_SCAN_CHUNK_RADIUS;

    int maxRadius() {
        return maxRadius;
    }

    void increment(int radius) {
        lock.lock();
        try {
            counts[radius]++;
            if (radius > maxRadius) {
                maxRadius = radius;
            }
        } finally {
            lock.unlock();
        }
    }

    void decrement(int radius) {
        lock.lock();
        try {
            if (counts[radius] > 0) {
                counts[radius]--;
            }
            if (radius == maxRadius && counts[radius] == 0) {
                int next = DEFAULT_SCAN_CHUNK_RADIUS;
                for (int i = MAX_SCAN_CHUNK_RADIUS; i > DEFAULT_SCAN_CHUNK_RADIUS; i--) {
                    if (counts[i] > 0) {
                        next = i;
                        break;
                    }
                }
                maxRadius = next;
            }
        } finally {
            lock.unlock();
        }
    }

    static int chunkRadiusOf(double viewRadiusBlocks) {
        int raw = ((int) Math.ceil(viewRadiusBlocks / 16.0D)) + 1;
        return Math.min(MAX_SCAN_CHUNK_RADIUS, Math.max(DEFAULT_SCAN_CHUNK_RADIUS, raw));
    }
}
