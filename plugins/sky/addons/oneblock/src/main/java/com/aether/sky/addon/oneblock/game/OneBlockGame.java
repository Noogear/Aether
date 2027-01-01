package com.aether.sky.addon.oneblock.game;

import com.aether.core.io.NamedLongState;
import com.aether.core.math.SeedMath;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.sky.addon.oneblock.rules.OneBlockEffects;
import com.aether.sky.addon.oneblock.rules.OneBlockExpeditions;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.addon.oneblock.rules.OneBlockSupplies;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress;

import java.util.UUID;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Owner-thread game state with volatile account revision and lock-free tag weight snapshot publication. */
public final class OneBlockGame {
    /** Internal OneBlock enum {@code Role}. */
    public enum Role { OVERWORLD, NETHER, END }
    /** Internal OneBlock enum {@code Stat}. */
    public enum Stat {
        RANK, HOME, LIFETIME, MINTED, SPENT, TAXED, EXPORTED, PAYOUT, TRANSFER, IMPORTED, TRADED,
        FEE, TAX_REMAINDER, JACKPOT, ATTEMPTS, GAMBLES, PORTAL_BADGE, COINS,
        CYCLE, STARTED, OW, NE, END_PROGRESS, PROGRESS, ACT, DUE, CLAIMED, ROUTE, COMPASS, CLEARS,
        REALM, LEFT, JUICED, BOSS, WAVE, CATALYST, STYLE
    }

    /** Internal OneBlock class {@code Account}. */
    public static final class Account {
        public final NamedLongState state = OneBlockState.create(false);
        public volatile boolean busy;
        public volatile long revision;
    }

    private final NamedLongState run = OneBlockState.create(true);
    public final OneBlockExpressions.Frame frame = new OneBlockExpressions.Frame(this);
    private volatile OneBlockEffects.Values effects;
    private long revision;
    public final Account account;
    public final java.util.List<OneBlockSupplies.Bundle> pendingDrops = new java.util.ArrayList<>();
    public final java.util.List<com.aether.core.execution.ActionProgram> programs = new java.util.ArrayList<>();
    public boolean sharedLoaded;
    public boolean gateOpen;
    public final it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<String> shared =
            new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<>();
    private final OneBlockExpressions.Frame passive = new OneBlockExpressions.Frame(this);
    public final UUID island;
    public final UUID player;
    public volatile OneBlockPack rules;
    public OneBlockExpeditions.@org.jspecify.annotations.Nullable Card expedition;
    private final long seed;
    public @org.jspecify.annotations.Nullable String notice;
    public YamlFxCodec.@org.jspecify.annotations.Nullable Fx noticeFx;

    public OneBlockGame(UUID island, UUID player, OneBlockPack rules, Account account) {
        this.island = island;
        this.player = player;
        this.rules = rules;
        this.account = account;
        bind(rules);
        seed = OneBlockProgress.stageSeed(island, player, 0, 71) ^ SeedMath.mix(rules.storage.hashCode());
        set(CYCLE, rank());
    }

    public void gate(boolean open) {
        if (gateOpen != open) effects.dirty = true;
        gateOpen = open;
    }

    public boolean on(OneBlockServices.Kind kind) { return rules.services.on(kind, frame); }
    public long value(String key) { return read(rules.symbols.slot(key)); }
    public long effectLevel(int slot) { return read(slot); }

    public OneBlockEffects.Values stats() { return stats(frame.role); }

    public OneBlockEffects.Values stats(Role role) {
        var current = effects;
        if (account.revision != revision) {
            revision = account.revision;
            current.dirty = true;
        }
        current.refresh(passive, rules.mechanics.holders, role);
        return current;
    }

    /** Thread-safe immutable snapshot for Netty/viewer weight lookups without touching mutable frames. */
    public OneBlockEffects.TagSnapshot tagSnapshot() { return effects.tagSnapshot; }

    public boolean stopFuel() { return rules.mechanics.stop(this); }

    public void bind(OneBlockPack next) {
        synchronized (account) { account.state.bind(next.symbols.player); }
        run.bind(next.symbols.run);
        bindParameters(next);
        frame.reserve(next.maxGrants);
        effects = new OneBlockEffects.Values(next.mechanics.tags.size(), next.weights.hasTags());
    }

    private void bindParameters(OneBlockPack next) {
        for (var pin : next.pins) {
            if (run.get(pin.index()) == 0) run.set(pin.index(), pin.value());
        }
    }

    public void adopt(OneBlockPack next) {
        bind(next);
        rules = next;
        rules.expeditions.restore(this);
        stopFuel();
        if (!vanilla() && get(CYCLE) == rank()) OneBlockPipeline.advanceActs(this);
        stats(Role.OVERWORLD);
    }

    public long read(int slot) { return slot < 0 ? run.get(~slot) : account.state.get(slot); }
    private int index(Stat key) {
        return key == Stat.COINS && rules.symbols.wallet != Integer.MAX_VALUE ? rules.symbols.wallet : OneBlockState.code(key);
    }
    public long get(Stat key) { return read(index(key)); }
    public int n(Stat key) { return Math.toIntExact(get(key)); }

    public void write(int slot, long value) {
        if (value < 0) throw new IllegalArgumentException("Negative OneBlock state");
        long old = read(slot);
        if (value != old && rules.mechanics.affects(slot, old, value)) {
            effects.dirty = true;
            if (slot >= 0) account.revision++;
        }
        if (slot < 0) run.set(~slot, value);
        else account.state.set(slot, value);
    }

    public void change(int slot, long delta) { write(slot, Math.addExact(read(slot), delta)); }
    public void set(Stat key, long value) { write(index(key), value); }
    public void add(Stat key, long delta) { set(key, Math.addExact(get(key), delta)); }

    public int rank() { return n(RANK); }
    public boolean vanilla() { return !rules.tracks.enabled || !rules.tracks.active.test(frame); }
    public long origin(long salt) { return SeedMath.mix(seed ^ salt); }
    public long entropy(long salt) { return SeedMath.mix(seed ^ (get(RANK) << 40) ^ salt); }
    public double roll(long salt) { return SeedMath.unit(entropy(get(LIFETIME) * 101 + salt)); }

    public long required() { return rules.tracks.goal(rank()); }
    public long overworld() { return rules.tracks.primary(rank()); }
    public long nether() { return rules.tracks.active(Role.NETHER, frame) ? rules.tracks.nether(rank()) : 0; }
    public int acts() { return rules.tracks.count(rank()); }

    public boolean ready() {
        return !vanilla() && rank() < rules.tracks.cap && get(OW) >= overworld() && get(NE) >= nether() && get(PROGRESS) >= required()
                && get(END_PROGRESS) >= rules.tracks.quota(Role.END, rank()) && expedition == null && get(CYCLE) == rank() && rules.tracks.ready.test(frame);
    }

    public long progress(Role role) {
        return get(switch (role) {
            case OVERWORLD -> Stat.OW;
            case NETHER -> Stat.NE;
            case END -> Stat.END_PROGRESS;
        });
    }

    public int waves() { return expedition == null ? 0 : expedition.waves().length; }
    public boolean inRealm(Role role) { return expedition != null && get(REALM) == role.ordinal() + 1 && get(LEFT) > 0; }
    public boolean mineable(Role role) {
        if (account.busy || get(CYCLE) != rank()) return false;
        var previous = frame.role;
        frame.role = role;
        try {
            return visible(role);
        } finally {
            frame.role = previous;
        }
    }

    public boolean visible(Role role) {
        if (vanilla()) return role == Role.OVERWORLD;
        return inRealm(role) || rules.tracks.open(role) && rules.tracks.active(role, frame) && (role != Role.END || !rules.tracks.sealed);
    }

    public void income(long coins) {
        long tax = 0;
        if (on(OneBlockServices.Kind.POOL) && rules.economy.when.test(frame)) {
            long taxable = Math.addExact(Math.multiplyExact(coins, rules.economy.taxBps), get(TAX_REMAINDER));
            tax = taxable / 10000;
            set(TAX_REMAINDER, taxable % 10000);
        }
        add(MINTED, coins);
        add(COINS, coins - tax);
        add(TAXED, tax);
        add(FEE, tax);
    }

    public boolean pay(long cost) {
        if (cost < 0 || get(COINS) < cost) return false;
        add(COINS, -cost);
        add(SPENT, cost);
        return true;
    }

    public void resetCycle() {
        run.clear();
        bindParameters(rules);
        expedition = null;
        effects.dirty = true;
        set(CYCLE, rank());
        stats(Role.OVERWORLD);
    }

    public OneBlockGame copy() {
        var copy = new OneBlockGame(island, player, rules, new Account());
        copy.publish(this);
        copy.programs.clear();
        copy.frame.role = frame.role;
        return copy;
    }

    public void publish(OneBlockGame draft) {
        account.state.copy(draft.account.state);
        account.revision++;
        run.copy(draft.run);
        gateOpen = draft.gateOpen;
        expedition = draft.expedition;
        programs.clear();
        programs.addAll(draft.programs);
        effects.dirty = true;
        stats(frame.role);
    }

    public NamedLongState.Snapshot playerSnapshot() { return account.state.snapshot(); }
    public NamedLongState.Snapshot runSnapshot() { return run.snapshot(); }
    public byte[] playerBytes() { return account.state.encode(); }
    public byte[] runBytes() { return run.encode(); }
    public static void restore(Account account, byte[] data) { account.state.decode(data); }
    public void restoreRun(byte[] data) {
        run.decode(data);
        bind(rules);
        rules.expeditions.restore(this);
        if (rank() > 10000 || get(REALM) > Role.values().length || get(BOSS) > 1 || get(JUICED) > 1 || get(CATALYST) > 1) {
            throw new IllegalStateException("Invalid OneBlock state");
        }
        stats(Role.OVERWORLD);
    }
}
