package com.aether.engine.particle;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.ParticleAccess;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Shared lock-free particle packet budget enforcing both server-wide emission caps and per-viewer
 * delivery caps across 50ms monotonic tick buckets, with 5-tier TPS/MSPT load scaling,
 * single-{@link AtomicLong} bit-packed bucket transitions, and {@link SessionRegistry}-backed
 * per-viewer quota slots.
 */
@ThreadSafe
public final class ParticleBudget implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ParticleBudget.class);
    private static final long BUCKET_NANOS = 50_000_000L;
    private static final int SPENT_BITS = 24;
    private static final long SPENT_MASK = (1L << SPENT_BITS) - 1L;
    private static final int MAX_SPENT = (int) SPENT_MASK;
    private static final long INITIAL_STATE = Long.MIN_VALUE;

    /** Emission priority governing load-tier shedding and quota bypass behavior. */
    public enum Priority {
        DECORATIVE,
        NORMAL,
        IMPORTANT,
        ESSENTIAL
    }

    /** 5-tier TPS/MSPT adaptive load profile scaling particle density and packet budgets. */
    public enum LoadTier {
        FULL(1.00D, 1.00D, 0),
        HIGH(0.85D, 0.85D, 0),
        BALANCED(0.65D, 0.65D, 1),
        LOW(0.40D, 0.40D, 2),
        CRITICAL(0.20D, 0.20D, 3);

        private final double pointScale;
        private final double budgetScale;
        private final int minPriorityOrdinal;

        LoadTier(double pointScale, double budgetScale, int minPriorityOrdinal) {
            this.pointScale = pointScale;
            this.budgetScale = budgetScale;
            this.minPriorityOrdinal = minPriorityOrdinal;
        }

        public double pointScale() { return pointScale; }
        public double budgetScale() { return budgetScale; }
        public int minPriorityOrdinal() { return minPriorityOrdinal; }
    }

    /** Immutable global and per-viewer per-50ms particle packet budget limits. */
    public record Config(int globalPacketsPerTick, int viewerPacketsPerTick, boolean enabled) {
        public static final Config DEFAULT = new Config(320, 48, true);
        public static final Config UNLIMITED = new Config(Integer.MAX_VALUE, Integer.MAX_VALUE, false);

        public Config {
            if (globalPacketsPerTick < 1) {
                throw new IllegalArgumentException("globalPacketsPerTick must be >= 1: " + globalPacketsPerTick);
            }
            if (viewerPacketsPerTick < 1) {
                throw new IllegalArgumentException("viewerPacketsPerTick must be >= 1: " + viewerPacketsPerTick);
            }
        }
    }

    private static final class ViewerQuota {
        final AtomicLong state = new AtomicLong(INITIAL_STATE);
    }

    private final SessionRegistry sessions;
    private final SessionKey<ViewerQuota> quotaKey;
    private final LongSupplier bucketClock;
    private final ParticleAccess particleAccess = ParticleBudget::buildPacketForSpec;
    private final AtomicLong globalState = new AtomicLong(INITIAL_STATE);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private @Nullable Registration metrics;
    private volatile Config config;
    private volatile LoadTier tier = LoadTier.FULL;

    public ParticleBudget(SessionRegistry sessions) {
        this(sessions, Config.DEFAULT, ParticleBudget::currentBucket);
    }

    public ParticleBudget(SessionRegistry sessions, Config config) {
        this(sessions, config, ParticleBudget::currentBucket);
    }

    public ParticleBudget(SessionRegistry sessions, Config config, LongSupplier bucketClock) {
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.config = Objects.requireNonNull(config, "config");
        this.bucketClock = Objects.requireNonNull(bucketClock, "bucketClock");
        this.quotaKey = sessions.keys().register(
                "aether:particle_quota",
                _ -> new ViewerQuota(),
                null,
                false
        );
        sessions.bindCapability(ParticleAccess.class, particleAccess);
    }

    /** Returns the monotonic 50ms tick bucket index (safe across Paper and Folia threads). */
    @HotPath
    public static long currentBucket() {
        return System.nanoTime() / BUCKET_NANOS;
    }

    /** Returns the active bucket index supplied by this budget's clock. */
    @HotPath
    public long activeBucket() {
        return bucketClock.getAsLong();
    }

    public Config config() { return config; }

    public void updateConfig(Config next) {
        this.config = Objects.requireNonNull(next, "next");
    }

    public LoadTier tier() { return tier; }

    public void setTier(LoadTier next) {
        this.tier = Objects.requireNonNull(next, "next");
    }

    public int effectiveGlobalCap() {
        Config cfg = this.config;
        if (!cfg.enabled()) return Integer.MAX_VALUE;
        return scaledCap(cfg.globalPacketsPerTick(), this.tier.budgetScale());
    }

    public int effectiveViewerCap() {
        Config cfg = this.config;
        if (!cfg.enabled()) return Integer.MAX_VALUE;
        return scaledCap(cfg.viewerPacketsPerTick(), this.tier.budgetScale());
    }

    /** Side-effect-free pre-check indicating whether {@code priority} is admitted under the active load tier. */
    @HotPath
    public boolean allowsPriority(Priority priority) {
        Objects.requireNonNull(priority, "priority");
        return !this.config.enabled()
                || priority == Priority.ESSENTIAL
                || priority.ordinal() >= this.tier.minPriorityOrdinal();
    }

    /** Updates the active {@link LoadTier} from a TPS reading in {@code [0, 20+]}. */
    public void updateFromTps(double tps) {
        if (!Double.isFinite(tps) || tps < 0.0D) {
            throw new IllegalArgumentException("tps must be finite and >= 0: " + tps);
        }
        if (tps >= 19.5D) tier = LoadTier.FULL;
        else if (tps >= 18.0D) tier = LoadTier.HIGH;
        else if (tps >= 16.0D) tier = LoadTier.BALANCED;
        else if (tps >= 13.0D) tier = LoadTier.LOW;
        else tier = LoadTier.CRITICAL;
    }

    public synchronized void start(ShardedEventLoopGroup.Scheduler scheduler) {
        if (!closed.get() && metrics == null) {
            metrics = scheduler.runAsyncRepeating(1000, 1000, this::refreshFromServerTps);
        }
    }

    private synchronized void stopSampling() {
        if (metrics != null) metrics.close();
        metrics = null;
    }

    /** Samples Paper's 5-second rolling MSPT (or 1-minute TPS fallback) to adapt load tier off-thread. */
    private void refreshFromServerTps() {
        if (closed.get() || Bukkit.getServer() == null) return;
        try {
            double mspt = Bukkit.getAverageTickTime();
            if (Double.isFinite(mspt) && mspt > 0.0D) {
                updateFromTps(Math.min(20.0D, 1000.0D / mspt));
                return;
            }
            double[] tps = Bukkit.getTPS();
            if (tps.length > 0 && Double.isFinite(tps[0]) && tps[0] > 0.0D) {
                updateFromTps(tps[0]);
            }
        } catch (UnsupportedOperationException unsupported) {
            stopSampling();
            LOG.debug("Global TPS/MSPT polling unsupported on this server runtime", unsupported);
        }
    }

    /** Reserves global emission packets in the current monotonic 50ms bucket; returns granted count (0 = drop). */
    @HotPath
    public int reserveGlobal(Priority priority, int requestedPackets) {
        return reserveGlobal(priority, requestedPackets, 1, activeBucket());
    }

    /**
     * Reserves global emission packets in {@code bucket}, scaling non-essential requests by the active
     * {@link LoadTier}. Returns {@code 0} when priority is shed or remaining budget is below {@code minPackets}.
     */
    @HotPath
    public int reserveGlobal(Priority priority, int requestedPackets, int minPackets, long bucket) {
        Objects.requireNonNull(priority, "priority");
        if (requestedPackets < 1) {
            throw new IllegalArgumentException("requestedPackets must be >= 1: " + requestedPackets);
        }
        if (minPackets < 1 || minPackets > requestedPackets) {
            throw new IllegalArgumentException("minPackets must be in [1, " + requestedPackets + "]: " + minPackets);
        }
        Config cfg = this.config;
        if (!cfg.enabled()) return requestedPackets;
        LoadTier active = this.tier;
        if (priority != Priority.ESSENTIAL && priority.ordinal() < active.minPriorityOrdinal()) {
            return 0;
        }
        if (priority == Priority.ESSENTIAL) {
            consumeUnbounded(globalState, bucket, requestedPackets);
            return requestedPackets;
        }
        int scaled = Math.max(minPackets, (int) Math.round(requestedPackets * active.pointScale()));
        int cap = scaledCap(cfg.globalPacketsPerTick(), active.budgetScale());
        return consumeUpTo(globalState, bucket, scaled, minPackets, cap);
    }

    /** Returns unused global packets previously reserved in {@code bucket} (e.g. when zero viewers were in range). */
    @HotPath
    public void refundGlobal(long bucket, int packets) {
        if (packets < 1) {
            throw new IllegalArgumentException("packets must be >= 1: " + packets);
        }
        if (!this.config.enabled()) return;
        while (true) {
            long cur = globalState.get();
            if ((cur >> SPENT_BITS) != bucket) return;
            int spent = (int) (cur & SPENT_MASK);
            int next = Math.max(0, spent - packets);
            if (next == spent || globalState.compareAndSet(cur, pack(bucket, next))) return;
        }
    }

    /** Reserves {@code packetCost} against {@code viewerId}'s per-50ms delivery cap in the current bucket. */
    @HotPath
    public boolean tryReserveViewer(UUID viewerId, Priority priority, int packetCost) {
        return tryReserveViewer(viewerId, priority, packetCost, activeBucket());
    }

    /** Reserves {@code packetCost} against {@code viewerId}'s per-50ms delivery cap in {@code bucket}. */
    @HotPath
    public boolean tryReserveViewer(UUID viewerId, Priority priority, int packetCost, long bucket) {
        Objects.requireNonNull(viewerId, "viewerId");
        Objects.requireNonNull(priority, "priority");
        if (packetCost < 1) {
            throw new IllegalArgumentException("packetCost must be >= 1: " + packetCost);
        }
        Config cfg = this.config;
        if (!cfg.enabled() || priority == Priority.ESSENTIAL) return true;
        LoadTier active = this.tier;
        if (priority.ordinal() < active.minPriorityOrdinal()) return false;
        AetherSession session = sessions.findOrAttachSynthetic(viewerId);
        if (session == null) return true;
        ViewerQuota quota = session.getOrCreate(quotaKey);
        int cap = scaledCap(cfg.viewerPacketsPerTick(), active.budgetScale());
        return consumeExact(quota.state, bucket, packetCost, cap);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            stopSampling();
            sessions.unbindCapability(ParticleAccess.class, particleAccess);
            sessions.keys().unregister(quotaKey);
        }
    }

    private static net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket buildPacketForSpec(
            double x, double y, double z, Object rawSpec,
            float spreadX, float spreadY, float spreadZ, float speed, int count
    ) {
        if (!(rawSpec instanceof ParticleFx.ParticleSpec spec)) {
            throw new IllegalArgumentException("Expected ParticleFx.ParticleSpec: " + rawSpec);
        }
        return EngineInternals.buildParticlePacket(
                x, y, z, spec.resolveOptions(), spec.isLongDistance(),
                spreadX, spreadY, spreadZ, speed, count
        );
    }

    private static long pack(long bucket, int spent) {
        return (bucket << SPENT_BITS) | (spent & SPENT_MASK);
    }

    private static void consumeUnbounded(AtomicLong stateRef, long bucket, int delta) {
        while (true) {
            long cur = stateRef.get();
            long curBucket = cur >> SPENT_BITS;
            if (bucket < curBucket) return;
            int spent = (bucket == curBucket) ? (int) (cur & SPENT_MASK) : 0;
            int next = (int) Math.min(MAX_SPENT, (long) spent + delta);
            if (stateRef.compareAndSet(cur, pack(bucket, next))) return;
        }
    }

    private static int consumeUpTo(AtomicLong stateRef, long bucket, int desired, int minPackets, int cap) {
        while (true) {
            long cur = stateRef.get();
            long curBucket = cur >> SPENT_BITS;
            if (bucket < curBucket) return 0;
            int spent = (bucket == curBucket) ? (int) (cur & SPENT_MASK) : 0;
            int remaining = cap - spent;
            if (remaining < minPackets) return 0;
            int grant = Math.min(desired, remaining);
            int next = Math.min(MAX_SPENT, spent + grant);
            if (stateRef.compareAndSet(cur, pack(bucket, next))) return grant;
        }
    }

    private static boolean consumeExact(AtomicLong stateRef, long bucket, int cost, int cap) {
        while (true) {
            long cur = stateRef.get();
            long curBucket = cur >> SPENT_BITS;
            if (bucket < curBucket) return false;
            int spent = (bucket == curBucket) ? (int) (cur & SPENT_MASK) : 0;
            int next = spent + cost;
            if (next > cap) return false;
            if (stateRef.compareAndSet(cur, pack(bucket, Math.min(MAX_SPENT, next)))) return true;
        }
    }

    private static int scaledCap(int baseCap, double scale) {
        return Math.max(1, (int) Math.round(baseCap * scale));
    }
}
