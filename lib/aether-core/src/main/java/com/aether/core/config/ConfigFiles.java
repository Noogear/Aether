package com.aether.core.config;

/**
 * Package-private mtime-granularity fingerprint helper shared by {@link ConfigDirectoryHandle}
 * and {@link LazyConfigDirectory} to prevent stale cache hits on 1-second mtime filesystems.
 */
final class ConfigFiles {

    static final long MTIME_GUARD_MILLIS = 2_000L;

    private ConfigFiles() {}

    static boolean isFreshFingerprint(
            long cachedMtime, long cachedSize, long diskMtime, long diskSize, long nowMillis
    ) {
        return cachedMtime == diskMtime
                && cachedSize == diskSize
                && (nowMillis - diskMtime) > MTIME_GUARD_MILLIS;
    }
}
