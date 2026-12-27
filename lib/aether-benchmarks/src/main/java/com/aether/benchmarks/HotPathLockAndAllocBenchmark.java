package com.aether.benchmarks;

import com.aether.engine.particle.ParticleBudget;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewNavHub.NavFrame;
import com.aether.gameplay.cooldown.Charges;
import com.aether.gameplay.cooldown.Cooldown;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.gameplay.protection.RegionIdentity;
import com.aether.gameplay.protection.RegionQuotaProvider;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.gameplay.protection.RegionQuotaService.CapMergeMode;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Measures lock-free fast paths and zero-allocation hits across {@link CooldownStore},
 * {@link ViewNavHub}, {@link PlayerVisibilityService}, and {@link RegionQuotaService}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class HotPathLockAndAllocBenchmark {

    private static final UUID OWNER = new UUID(0xA37E_1000L, 1L);
    private static final UUID OTHER = new UUID(0xA37E_1000L, 2L);
    private static final long ONE_NANO = 1L;
    private static final Duration ONE_SEC = Duration.ofSeconds(1L);
    private static final RegionIdentity ISLAND = new RegionIdentity("sky", OWNER.toString(), OWNER);

    private Cooldown skill;
    private Charges charges;
    private ViewNavHub navHub;
    private PlayerVisibilityService visibility;
    private RegionQuotaService quotas = new RegionQuotaService();
    private @Nullable SessionRegistry sessions;
    private @Nullable ParticleBudget particleBudget;
    private long budgetBucket;

    @Setup(Level.Trial)
    public void setUp() {
        var cooldowns = new CooldownStore(CooldownStore.DEFAULT_MAX_OWNERS);
        skill = cooldowns.timer("skill");
        charges = cooldowns.charges("charge", 5, ONE_SEC);
        skill.tryAcquire(OWNER, ONE_NANO);
        charges.consume(OWNER);

        sessions = SessionRegistry.forStandalone();
        navHub = new ViewNavHub(sessions);
        NavFrame frame = new NavFrame(PrevSnapshot.EMPTY, () -> {});
        navHub.push(OWNER, frame);
        navHub.push(OWNER, frame);

        visibility = new PlayerVisibilityService(null, sessions);
        visibility.setVanished(OWNER, false);

        quotas = new RegionQuotaService();
        quotas.registerProvider(new RegionQuotaProvider() {
            @Override public String id() { return "bench-quota"; }
            @Override public int priority() { return 10; }
            @Override public @Nullable RegionIdentity resolveRegion(World world, int x, int y, int z) { return ISLAND; }
            @Override public int quotaCap(RegionIdentity region, String key) { return "minions".equals(key) ? 12 : -1; }
        });

        particleBudget = new ParticleBudget(sessions, new ParticleBudget.Config(1_000_000, 1_000_000, true));
        particleBudget.tryReserveViewer(OWNER, ParticleBudget.Priority.NORMAL, 1, 0L);
        budgetBucket = 64L;
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (particleBudget != null) particleBudget.close();
        navHub.close();
        visibility.close();
        if (sessions != null) sessions.close();
    }

    @Benchmark
    public boolean cooldownTryAcquireHotHit() {
        return skill.tryAcquire(OWNER, ONE_NANO);
    }

    @Benchmark
    public int cooldownAvailableChargesHotHit() {
        return charges.available(OWNER);
    }

    @Benchmark
    public int viewNavHubDepthAndCanGoBack() {
        return navHub.depth(OWNER) + (navHub.canGoBack(OWNER) ? 1 : 0);
    }

    @Benchmark
    public boolean visibilityCanSeeAsyncNoHides() {
        return visibility.canSeeAsync(OWNER, OTHER);
    }

    @Benchmark
    public int regionQuotaResolveCap() {
        return quotas.resolveCap(ISLAND, "minions", 4, CapMergeMode.MAX);
    }

    @Benchmark
    public boolean particleBudgetReserveRefundAndViewerHotHit() {
        ParticleBudget budget = particleBudget;
        if (budget == null) return false;
        long b = (++budgetBucket) >>> 6;
        int granted = budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 1, 1, b);
        boolean ok = budget.tryReserveViewer(OWNER, ParticleBudget.Priority.NORMAL, 1, b);
        budget.refundGlobal(b, granted);
        return ok;
    }
}
