package com.aether.sky.addon.oneblock.storage;

import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards;
import com.aether.sky.addon.oneblock.rules.OneBlockRoutes;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.addon.oneblock.rules.OneBlockWeights;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.sky.addon.oneblock.storage.OneBlockContainerVault.ContainerHandle;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.ProgressRecord;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.StageView;
import org.bukkit.block.data.BlockData;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mutable per-(islandId, playerId) live session state holding cached {@link StageView},
 * coalesced dirty-queue state, and the single authoritative active {@link ContainerHandle}.
 */
@ThreadSafe
public final class OneBlockLiveProgress {
    /** Internal OneBlock record {@code AnchorSnapshot}. */
    public record AnchorSnapshot(
            long stateSeq,
            long minedCount,
            int stage,
            int phaseIndex,
            int local,
            UUID sequence,
            boolean visible,
            boolean vanilla,
            boolean gateActive,
            OneBlockConfig.PhaseConfig phase
    ) {}

    private record CachedStage(StageView view, long stateSeq, long tagVersion) {}

    /** Lock-free visual disguise snapshot published on the tick thread for Netty outbound reads. */
    public record PublishedMask(
            BlockData blockData, @Nullable BlockData litBlockData,
            int configGen, long blockEpoch, long stateSeq, long tagVersion
    ) {
        public BlockData select(boolean lit) {
            return lit && litBlockData != null ? litBlockData : blockData;
        }
    }

    public final OneBlockWeights.Window weights = new OneBlockWeights.Window();

    public static final byte[] EMPTY_BLOB = new byte[0];

    private final UUID islandId;
    private final UUID playerId;
    private volatile long stateSeq;
    private volatile long minedCount;
    private volatile int stage;
    private volatile int containerStage = -1;
    private volatile byte @Nullable [] containerBlob;
    private final AtomicBoolean containerBlobDirty = new AtomicBoolean();
    private final AtomicLong containerEditSeq = new AtomicLong();
    private long committedContainerSeq = -1L;
    private volatile boolean furnaceLit;
    private volatile boolean mutatedLocally;
    public final OneBlockRun run;
    public final OneBlockGame.Role role;
    private volatile @Nullable CachedStage cachedView;
    private volatile @Nullable PublishedMask publishedMask;
    private final AtomicBoolean maskWarmupPending = new AtomicBoolean();
    private volatile int phaseIndex;
    private volatile UUID sequence;
    private int seededRank = -1;
    private volatile boolean visible;
    private volatile boolean vanilla;
    private volatile boolean gateActive;
    private volatile int local;
    private volatile OneBlockConfig.PhaseConfig phase;

    public AnchorSnapshot snapshot() {
        for (;;) {
            long s1 = stateSeq;
            if ((s1 & 1L) != 0L) {
                Thread.onSpinWait();
                continue;
            }
            long m = minedCount;
            int st = stage;
            int idx = phaseIndex;
            int loc = local;
            UUID seq = sequence;
            boolean vis = visible;
            boolean van = vanilla;
            boolean gate = gateActive;
            OneBlockConfig.PhaseConfig ph = phase;
            if (stateSeq == s1) {
                return new AnchorSnapshot(s1, m, st, idx, loc, seq, vis, van, gate, ph);
            }
        }
    }

    public UUID sequence() { return sequence; }
    public boolean visible() { return visible; }
    public boolean vanilla() { return vanilla; }
    public boolean gateActive() { return gateActive; }
    public int local() { return local; }
    public OneBlockConfig.PhaseConfig phase() { return phase; }
    public int position() { return phaseIndex; }

    public synchronized void refreshIndex() {
        publishIndex(minedCount, stage);
    }

    private void publishIndex(long nextMined, int nextStage) {
        UUID nextSequence = sequence;
        if (seededRank != run.game.rank()) {
            seededRank = run.game.rank();
            nextSequence = new UUID(islandId.getMostSignificantBits() ^ ((long) seededRank << 32),
                    islandId.getLeastSignificantBits() ^ role.ordinal());
        }
        var frame = run.game.frame;
        var previous = frame.role;
        frame.role = role;
        boolean vis;
        boolean van;
        boolean gate;
        int idx;
        int loc;
        OneBlockConfig.PhaseConfig ph;
        try {
            vis = run.game.visible(role);
            van = run.game.vanilla();
            gate = role == OneBlockGame.Role.END && run.game.on(OneBlockServices.Kind.GATE);
            var rules = run.game.rules;
            idx = van ? 0 : OneBlockRoutes.index(run.game, role, nextMined);
            loc = van ? nextStage + 1 : OneBlockRoutes.local(run.game, role, nextMined);
            ph = van ? rules.phases.phaseForMined(nextMined) : rules.route.phase(idx);
        } finally {
            frame.role = previous;
        }
        long seq = stateSeq + 1L;
        stateSeq = seq;
        minedCount = nextMined;
        stage = nextStage;
        phaseIndex = idx;
        local = loc;
        sequence = nextSequence;
        visible = vis;
        vanilla = van;
        gateActive = gate;
        phase = ph;
        cachedView = null;
        stateSeq = seq + 1L;
    }

    private final AtomicReference<@Nullable ContainerHandle> activeContainer = new AtomicReference<>();

    public OneBlockLiveProgress(OneBlockRun run, OneBlockGame.Role role) {
        this.run = run;
        this.role = role;
        this.islandId = run.game.island;
        this.playerId = run.game.player;
        refreshIndex();
    }

    public UUID islandId() { return islandId; }
    public UUID playerId() { return playerId; }
    public long minedCount() { return minedCount; }
    public int stage() { return stage; }
    public int containerStage() { return containerStage; }
    public byte @Nullable [] containerBlob() { return containerBlob; }
    public boolean mutatedLocally() { return mutatedLocally; }
    public boolean isFurnaceLit() { return furnaceLit; }
    public void invalidate() { cachedView = null; }
    public @Nullable ContainerHandle activeContainer() { return activeContainer.get(); }

    public void setFurnaceLit(boolean lit) {
        this.furnaceLit = lit;
    }

    public @Nullable StageView cachedView(int configGen, long blockEpoch, long tagVersion) {
        long s1 = stateSeq;
        if ((s1 & 1L) != 0L) return null;
        CachedStage entry = cachedView;
        if (entry == null || entry.stateSeq() != s1 || entry.tagVersion() != tagVersion) return null;
        StageView view = entry.view();
        if (view.configGen() != configGen || view.blockEpoch() != blockEpoch) return null;
        return stateSeq == s1 ? view : null;
    }

    public @Nullable PublishedMask exactPublishedMask(int configGen, long blockEpoch, long tagVersion) {
        long s1 = stateSeq;
        if ((s1 & 1L) != 0L) return null;
        PublishedMask mask = publishedMask;
        if (mask == null || mask.stateSeq() != s1 || mask.tagVersion() != tagVersion) return null;
        if (mask.configGen() != configGen || mask.blockEpoch() != blockEpoch) return null;
        return stateSeq == s1 ? mask : null;
    }

    public @Nullable PublishedMask lastPublishedMask(int configGen, long blockEpoch) {
        PublishedMask mask = publishedMask;
        if (mask == null || mask.configGen() != configGen || mask.blockEpoch() != blockEpoch) return null;
        return mask;
    }

    public boolean tryScheduleMaskWarmup() {
        return maskWarmupPending.compareAndSet(false, true);
    }

    public void clearMaskWarmup() {
        maskWarmupPending.set(false);
    }

    public void cacheView(AnchorSnapshot snap, long tagVersion, StageView view) {
        if (this.stateSeq != snap.stateSeq()) return;
        if (view.blockData() != null) {
            this.publishedMask = new PublishedMask(
                    view.blockData(), view.litBlockData(),
                    view.configGen(), view.blockEpoch(), snap.stateSeq(), tagVersion
            );
        }
        if (!view.phase().hasConditions()) {
            this.cachedView = new CachedStage(view, snap.stateSeq(), tagVersion);
        }
    }

    public synchronized void applyLoadedIfUntouched(ProgressRecord record) {
        if (mutatedLocally) return;
        this.containerStage = record.containerStage();
        this.containerBlob = record.containerBlob();
        this.containerBlobDirty.set(false);
        this.committedContainerSeq = containerEditSeq.incrementAndGet();
        this.furnaceLit = false;
        publishIndex(record.minedCount(), record.stage());
    }

    public void advanceStage() {
        synchronized (run.game.account) {
            run.urgent |= OneBlockPipeline.mine(run.game, role);
            int previous = phaseIndex;
            nextBlock();
            if (previous != phaseIndex && !run.game.vanilla()) {
                run.game.rules.mechanics.fire(OneBlockRewards.Event.PHASE_COMPLETE, run.game);
                OneBlockPipeline.advanceActs(run.game);
            }
            if (run.game.rules.dynamicVisibility) run.refreshAnchors();
        }
    }

    private synchronized void nextBlock() {
        this.mutatedLocally = true;
        this.containerStage = -1;
        this.containerBlob = null;
        this.containerBlobDirty.set(false);
        this.committedContainerSeq = containerEditSeq.incrementAndGet();
        this.furnaceLit = false;
        publishIndex(this.minedCount + 1L, this.stage + 1);
    }

    public synchronized ProgressRecord setProgress(long newMined, int newStage) {
        this.mutatedLocally = true;
        this.containerStage = -1;
        this.containerBlob = null;
        this.containerBlobDirty.set(false);
        this.committedContainerSeq = containerEditSeq.incrementAndGet();
        this.furnaceLit = false;
        publishIndex(newMined, newStage);
        return snapshotDirect();
    }

    public synchronized void updateContainerState(int activeStage, byte @Nullable [] blob) {
        this.mutatedLocally = true;
        this.containerStage = activeStage;
        this.containerBlob = blob;
        this.containerBlobDirty.set(false);
        this.committedContainerSeq = containerEditSeq.incrementAndGet();
    }

    public synchronized void markContainerInitialized(int activeStage, boolean dirty) {
        this.mutatedLocally = true;
        this.containerStage = activeStage;
        if (!dirty) {
            this.containerBlob = EMPTY_BLOB;
        }
        if (dirty) {
            containerEditSeq.incrementAndGet();
            this.containerBlobDirty.set(true);
        } else {
            this.containerBlobDirty.set(false);
            this.committedContainerSeq = containerEditSeq.incrementAndGet();
        }
    }

    public void markContainerBlobDirty() {
        this.mutatedLocally = true;
        containerEditSeq.incrementAndGet();
        this.containerBlobDirty.set(true);
    }

    public boolean consumeContainerBlobDirty() {
        return containerBlobDirty.getAndSet(false);
    }

    public void attachContainer(ContainerHandle inv) {
        ContainerHandle prev = activeContainer.getAndSet(inv);
        this.furnaceLit = inv.isLit();
        if (prev != null && prev != inv) prev.invalidateAndFreeze();
    }

    public @Nullable ContainerHandle claimAnyContainer() {
        this.furnaceLit = false;
        return activeContainer.getAndSet(null);
    }

    public void freezeContainer() {
        this.furnaceLit = false;
        ContainerHandle inv = activeContainer.getAndSet(null);
        if (inv != null) inv.invalidateAndFreeze();
    }

    public void syncContainerBlobIfDirty() {
        if (!containerBlobDirty.get()) return;
        ContainerHandle inv = activeContainer.get();
        if (inv == null || inv.isFrozen()) {
            containerBlobDirty.compareAndSet(true, false);
            return;
        }
        syncContainerBlob(inv, false);
    }

    public boolean syncContainerBlob(ContainerHandle inv, boolean force) {
        if (!force && !containerBlobDirty.get()) return false;
        long observedSeq = containerEditSeq.get();
        int expectedStage = this.stage;
        if (inv.isFrozen() || this.containerStage != expectedStage) {
            if (!force) containerBlobDirty.compareAndSet(true, false);
            return false;
        }
        return commitContainerBlob(inv, force, expectedStage, observedSeq, inv.serializeOrEmpty());
    }

    private synchronized boolean commitContainerBlob(
            ContainerHandle inv, boolean force, int expectedStage, long observedSeq, byte[] serialized
    ) {
        ContainerHandle current = activeContainer.get();
        boolean ownerMatches = current == inv || (force && current == null);
        if (this.stage != expectedStage || this.containerStage != expectedStage
                || !ownerMatches || observedSeq < this.committedContainerSeq) {
            return false;
        }
        this.mutatedLocally = true;
        this.containerBlob = serialized;
        this.committedContainerSeq = observedSeq;
        if (containerEditSeq.get() == observedSeq) containerBlobDirty.set(false);
        return true;
    }

    public synchronized ProgressRecord snapshotDirect() {
        return new ProgressRecord(islandId, playerId, minedCount, stage, containerStage, containerBlob);
    }
}
