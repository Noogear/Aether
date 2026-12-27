package com.aether.engine.ui.hud;

import com.aether.core.loop.ManualShardScheduler;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.HudOutput;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionRegistry;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Drives a real shard with manual dispatch and clock pulses. */
public final class HudFixture implements AutoCloseable {
    private enum Empty implements HudOutput, HudOutput.Bar {
        INSTANCE;
        @Override public void actionBar(Component message) {}
        @Override public Bar show(BossBar model) { return this; }
        @Override public void title(Component title) {}
        @Override public void progress(float progress) {}
        @Override public void style(BossBar.Color color, BossBar.Overlay overlay) {}
        @Override public void remove() {}
    }

    final ManualShardScheduler scheduler = new ManualShardScheduler();
    final List<Throwable> failures = new ArrayList<>();
    final SessionRegistry sessions = SessionRegistry.forStandalone();
    final ShardedEventLoopGroup loops;
    public final HudArbitrator hud;

    public HudFixture() {
        this(3, System::nanoTime, id -> Empty.INSTANCE);
    }

    HudFixture(int limit, LongSupplier clock, HudOutput.Factory factory) {
        this(1, limit, clock, factory);
    }

    HudFixture(int shards, int limit, LongSupplier clock, HudOutput.Factory factory) {
        loops = new ShardedEventLoopGroup(scheduler, shards, failures::add);
        sessions.bindCapability(HudOutput.Factory.class, factory);
        hud = new HudArbitrator(sessions, loops, limit, clock);
    }

    public AetherSession attach(UUID id) {
        return sessions.attachSynthetic(id, null);
    }

    /** Exposes the actual callback measured independently of the shared scheduling machinery. */
    public Runnable heartbeat(UUID id) {
        drain();
        if (scheduler.activeClocks() == 0) throw new IllegalStateException("No clock");
        return Objects.requireNonNull(sessions.require(id).get(hud.hudKey));
    }

    void drain() { scheduler.drain(); }

    void tick() {
        drain();
        for (int i = 0; i < 10; i++) scheduler.pulse();
        drain();
    }

    @Override public void close() {
        hud.close();
        loops.close();
        sessions.close();
        if (!failures.isEmpty()) throw new AssertionError(failures.getFirst());
    }
}
