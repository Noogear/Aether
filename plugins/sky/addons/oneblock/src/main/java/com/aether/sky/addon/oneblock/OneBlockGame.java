package com.aether.sky.addon.oneblock;

import java.util.UUID;

import static com.aether.sky.addon.oneblock.OneBlockGame.Stat.*;

/** Owner-thread game state with volatile account revision and lock-free tag weight snapshot publication. */
final class OneBlockGame {
    enum Role { OVERWORLD, NETHER, END }
    enum Stat {
        RANK, HOME, LIFETIME, MINTED, SPENT, TAXED, EXPORTED, PAYOUT, TRANSFER, IMPORTED, TRADED,
        FEE, TAX_REMAINDER, JACKPOT, ATTEMPTS, GAMBLES, PORTAL_BADGE, COINS,
        CYCLE, STARTED, OW, NE, END_PROGRESS, PROGRESS, ACT, DUE, CLAIMED, ROUTE, COMPASS, CLEARS,
        REALM, LEFT, JUICED, BOSS, WAVE, CATALYST, STYLE
    }

    static final class Account {
        final OneBlockState state = new OneBlockState(false);
        volatile boolean busy;
        volatile long revision;
    }

    private final OneBlockState run = new OneBlockState(true);
    final OneBlockExpressions.Frame frame = new OneBlockExpressions.Frame(this);
    private volatile OneBlockEffects.Values effects;
    private long revision;
    final Account account;
    final java.util.List<OneBlockSupplies.Bundle> pendingDrops = new java.util.ArrayList<>();
    final java.util.List<com.aether.core.execution.ActionProgram> programs = new java.util.ArrayList<>();
    boolean sharedLoaded;
    boolean gateOpen;
    final it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<String> shared =
            new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<>();
    private final OneBlockExpressions.Frame passive = new OneBlockExpressions.Frame(this);
    final UUID island;
    final UUID player;
    volatile OneBlockPack rules;
    OneBlockExpeditions.@org.jspecify.annotations.Nullable Card expedition;
    private final long seed;
    @org.jspecify.annotations.Nullable String notice;
    OneBlockFxCodec.@org.jspecify.annotations.Nullable Fx noticeFx;

    OneBlockGame(UUID island, UUID player, OneBlockPack rules, Account account) {
        this.island = island;
        this.player = player;
        this.rules = rules;
        this.account = account;
        bind(rules);
        seed = OneBlockProgress.stageSeed(island, player, 0, 71) ^ OneBlockProgress.splitMix64(rules.storage.hashCode());
        set(CYCLE, rank());
    }

    void gate(boolean open) {
        if (gateOpen != open) effects.dirty = true;
        gateOpen = open;
    }

    boolean on(OneBlockServices.Kind kind) { return rules.services.on(kind, frame); }
    long value(String key) { return read(rules.symbols.slot(key)); }
    long effectLevel(int slot) { return read(slot); }

    OneBlockEffects.Values stats() { return stats(frame.role); }

    OneBlockEffects.Values stats(Role role) {
        var current = effects;
        if (account.revision != revision) {
            revision = account.revision;
            current.dirty = true;
        }
        current.refresh(passive, rules.mechanics.holders, role);
        return current;
    }

    /** Thread-safe immutable snapshot for Netty/viewer weight lookups without touching mutable frames. */
    OneBlockEffects.TagSnapshot tagSnapshot() { return effects.tagSnapshot; }

    boolean stopFuel() { return rules.mechanics.stop(this); }

    void bind(OneBlockPack next) {
        synchronized (account) { account.state.bind(next.symbols.player); }
        run.bind(next.symbols.run);
        bindParameters(next);
        frame.reserve(next.maxGrants);
        effects = new OneBlockEffects.Values(next.mechanics.tags.size(), next.weights.hasTags());
    }

    private void bindParameters(OneBlockPack next) {
        for (var pin : next.pins) {
            if (run.values[pin.index()] == 0) run.values[pin.index()] = pin.value();
        }
    }

    void adopt(OneBlockPack next) {
        bind(next);
        rules = next;
        rules.expeditions.restore(this);
        stopFuel();
        if (!vanilla() && get(CYCLE) == rank()) OneBlockPipeline.advanceActs(this);
        stats(Role.OVERWORLD);
    }

    long read(int slot) { return slot < 0 ? run.values[~slot] : account.state.values[slot]; }
    private int index(Stat key) {
        return key == Stat.COINS && rules.symbols.wallet != Integer.MAX_VALUE ? rules.symbols.wallet : OneBlockState.code(key);
    }
    long get(Stat key) { return read(index(key)); }
    int n(Stat key) { return Math.toIntExact(get(key)); }

    void write(int slot, long value) {
        if (value < 0) throw new IllegalArgumentException("Negative OneBlock state");
        long old = read(slot);
        if (value != old && rules.mechanics.affects(slot, old, value)) {
            effects.dirty = true;
            if (slot >= 0) account.revision++;
        }
        if (slot < 0) run.values[~slot] = value;
        else account.state.values[slot] = value;
    }

    void change(int slot, long delta) { write(slot, Math.addExact(read(slot), delta)); }
    void set(Stat key, long value) { write(index(key), value); }
    void add(Stat key, long delta) { set(key, Math.addExact(get(key), delta)); }

    int rank() { return n(RANK); }
    boolean vanilla() { return !rules.tracks.enabled || !rules.tracks.active.test(frame); }
    long origin(long salt) { return OneBlockProgress.splitMix64(seed ^ salt); }
    long entropy(long salt) { return OneBlockProgress.splitMix64(seed ^ (get(RANK) << 40) ^ salt); }
    double roll(long salt) { return OneBlockProgress.toUnitDouble(entropy(get(LIFETIME) * 101 + salt)); }

    long required() { return rules.tracks.goal(rank()); }
    long overworld() { return rules.tracks.primary(rank()); }
    long nether() { return rules.tracks.active(Role.NETHER, frame) ? rules.tracks.nether(rank()) : 0; }
    int acts() { return rules.tracks.count(rank()); }

    boolean ready() {
        return !vanilla() && rank() < rules.tracks.cap && get(OW) >= overworld() && get(NE) >= nether() && get(PROGRESS) >= required()
                && get(END_PROGRESS) >= rules.tracks.quota(Role.END, rank()) && expedition == null && get(CYCLE) == rank() && rules.tracks.ready.test(frame);
    }

    long progress(Role role) {
        return get(switch (role) {
            case OVERWORLD -> Stat.OW;
            case NETHER -> Stat.NE;
            case END -> Stat.END_PROGRESS;
        });
    }

    int waves() { return expedition == null ? 0 : expedition.waves().length; }
    boolean inRealm(Role role) { return expedition != null && get(REALM) == role.ordinal() + 1 && get(LEFT) > 0; }
    boolean mineable(Role role) {
        if (account.busy || get(CYCLE) != rank()) return false;
        var previous = frame.role;
        frame.role = role;
        try {
            return visible(role);
        } finally {
            frame.role = previous;
        }
    }

    boolean visible(Role role) {
        if (vanilla()) return role == Role.OVERWORLD;
        return inRealm(role) || rules.tracks.open(role) && rules.tracks.active(role, frame) && (role != Role.END || !rules.tracks.sealed);
    }

    void income(long coins) {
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

    boolean pay(long cost) {
        if (cost < 0 || get(COINS) < cost) return false;
        add(COINS, -cost);
        add(SPENT, cost);
        return true;
    }

    void resetCycle() {
        run.clear();
        bindParameters(rules);
        expedition = null;
        effects.dirty = true;
        set(CYCLE, rank());
        stats(Role.OVERWORLD);
    }

    OneBlockGame copy() {
        var copy = new OneBlockGame(island, player, rules, new Account());
        copy.publish(this);
        copy.programs.clear();
        copy.frame.role = frame.role;
        return copy;
    }

    void publish(OneBlockGame draft) {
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

    byte[] playerBytes() { return account.state.encode(); }
    byte[] runBytes() { return run.encode(); }
    static void restore(Account account, byte[] data) { account.state.decode(data); }
    void restoreRun(byte[] data) {
        run.decode(data);
        bind(rules);
        rules.expeditions.restore(this);
        if (rank() > 10000 || get(REALM) > Role.values().length || get(BOSS) > 1 || get(JUICED) > 1 || get(CATALYST) > 1) {
            throw new IllegalStateException("Invalid OneBlock state");
        }
        stats(Role.OVERWORLD);
    }
}
