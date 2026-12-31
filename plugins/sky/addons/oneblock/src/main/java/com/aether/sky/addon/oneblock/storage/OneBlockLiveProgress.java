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
import org.jspecify.annotations.Nullable;

import java.util.UUID;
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

    public final OneBlockWeights.Window weights = new OneBlockWeights.Window();

    public static final byte[] EMPTY_BLOB = new byte[0];

    private final UUID islandId;
    private final UUID playerId;
    private volatile long stateSeq;
    private volatile long minedCount;
    private volatile int stage;
    private volatile int containerStage = -1;
    private volatile byte @Nullable [] containerBlob;
    private volatile boolean containerBlobDirty;
    private volatile boolean furnaceLit;
    private volatile boolean mutatedLocally;
    public final OneBlockRun run;
    public final OneBlockGame.Role role;
    private volatile @Nullable CachedStage cachedView;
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

    public void cacheView(AnchorSnapshot snap, long tagVersion, StageView view) {
        if (!view.phase().hasConditions() && this.stateSeq == snap.stateSeq()) {
            this.cachedView = new CachedStage(view, snap.stateSeq(), tagVersion);
        }
    }

    public synchronized void applyLoadedIfUntouched(ProgressRecord record) {
        if (mutatedLocally) return;
        this.containerStage = record.containerStage();
        this.containerBlob = record.containerBlob();
        this.containerBlobDirty = false;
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
        this.containerBlobDirty = false;
        this.furnaceLit = false;
        publishIndex(this.minedCount + 1L, this.stage + 1);
    }

    public synchronized ProgressRecord setProgress(long newMined, int newStage) {
        this.mutatedLocally = true;
        this.containerStage = -1;
        this.containerBlob = null;
        this.containerBlobDirty = false;
        this.furnaceLit = false;
        publishIndex(newMined, newStage);
        return snapshotDirect();
    }

    public synchronized void updateContainerState(int activeStage, byte @Nullable [] blob) {
        this.mutatedLocally = true;
        this.containerStage = activeStage;
        this.containerBlob = blob;
        this.containerBlobDirty = false;
    }

    public synchronized void markContainerInitialized(int activeStage, boolean dirty) {
        this.mutatedLocally = true;
        this.containerStage = activeStage;
        if (!dirty) {
            this.containerBlob = EMPTY_BLOB;
        }
        this.containerBlobDirty = dirty;
    }

    public void markContainerBlobDirty() {
        this.mutatedLocally = true;
        this.containerBlobDirty = true;
    }

    public boolean consumeContainerBlobDirty() {
        if (!containerBlobDirty) return false;
        containerBlobDirty = false;
        return true;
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

    public synchronized void syncContainerBlobIfDirty() {
        if (!consumeContainerBlobDirty()) return;
        ContainerHandle inv = activeContainer.get();
        if (inv == null || inv.isFrozen() || containerStage != stage) return;
        byte[] serialized = OneBlockContainerVault.isEmpty(inv) ? EMPTY_BLOB : inv.serializeAsBytes();
        updateContainerState(stage, serialized);
    }

    public synchronized ProgressRecord snapshotDirect() {
        return new ProgressRecord(islandId, playerId, minedCount, stage, containerStage, containerBlob);
    }
}
