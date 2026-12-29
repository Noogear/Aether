package com.aether.sky.addon.oneblock;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.sky.addon.oneblock.OneBlockContainerVault.ContainerHandle;
import com.aether.sky.addon.oneblock.OneBlockProgress.ProgressRecord;
import com.aether.sky.addon.oneblock.OneBlockProgress.StageView;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mutable per-(islandId, playerId) live session state holding cached {@link StageView},
 * coalesced dirty-queue state, and the single authoritative active {@link ContainerHandle}.
 */
@ThreadSafe
final class OneBlockLiveProgress {

    static final byte[] EMPTY_BLOB = new byte[0];

    private final UUID islandId;
    private final UUID playerId;
    private volatile long minedCount;
    private volatile int stage;
    private volatile int containerStage = -1;
    private volatile byte @Nullable [] containerBlob;
    private volatile boolean containerBlobDirty;
    private volatile boolean furnaceLit;
    private volatile boolean mutatedLocally;
    private volatile long mutationEpoch;
    private volatile @Nullable StageView cachedView;
    private final AtomicBoolean dirtyQueued = new AtomicBoolean();
    private final AtomicReference<@Nullable ContainerHandle> activeContainer = new AtomicReference<>();

    OneBlockLiveProgress(UUID islandId, UUID playerId) {
        this.islandId = islandId;
        this.playerId = playerId;
    }

    UUID islandId() { return islandId; }
    UUID playerId() { return playerId; }
    long minedCount() { return minedCount; }
    int stage() { return stage; }
    int containerStage() { return containerStage; }
    byte @Nullable [] containerBlob() { return containerBlob; }
    boolean mutatedLocally() { return mutatedLocally; }
    boolean isFurnaceLit() { return furnaceLit; }
    long mutationEpoch() { return mutationEpoch; }
    @Nullable ContainerHandle activeContainer() { return activeContainer.get(); }

    void setFurnaceLit(boolean lit) {
        this.furnaceLit = lit;
    }

    @Nullable StageView cachedView(int configGen, long blockEpoch) {
        StageView view = cachedView;
        return view != null && view.configGen() == configGen
                && view.blockEpoch() == blockEpoch && view.stage() == stage ? view : null;
    }

    void cacheView(StageView view) {
        this.cachedView = view;
    }

    synchronized void applyLoadedIfUntouched(ProgressRecord record) {
        if (mutatedLocally) return;
        this.minedCount = record.minedCount();
        this.stage = record.stage();
        this.containerStage = record.containerStage();
        this.containerBlob = record.containerBlob();
        this.containerBlobDirty = false;
        this.furnaceLit = false;
        this.cachedView = null;
    }

    synchronized void advanceStage() {
        this.mutatedLocally = true;
        this.minedCount++;
        this.stage++;
        this.containerStage = -1;
        this.containerBlob = null;
        this.containerBlobDirty = false;
        this.furnaceLit = false;
        this.cachedView = null;
    }

    synchronized ProgressRecord setProgress(long newMined, int newStage) {
        this.mutatedLocally = true;
        this.minedCount = newMined;
        this.stage = newStage;
        this.containerStage = -1;
        this.containerBlob = null;
        this.containerBlobDirty = false;
        this.furnaceLit = false;
        this.cachedView = null;
        return snapshotDirect();
    }

    synchronized void updateContainerState(int activeStage, byte @Nullable [] blob) {
        this.mutatedLocally = true;
        this.containerStage = activeStage;
        this.containerBlob = blob;
        this.containerBlobDirty = false;
    }

    synchronized void markContainerInitialized(int activeStage, boolean dirty) {
        this.mutatedLocally = true;
        this.containerStage = activeStage;
        if (!dirty) {
            this.containerBlob = EMPTY_BLOB;
        }
        this.containerBlobDirty = dirty;
    }

    void markContainerBlobDirty() {
        this.mutatedLocally = true;
        this.containerBlobDirty = true;
    }

    boolean consumeContainerBlobDirty() {
        if (!containerBlobDirty) return false;
        containerBlobDirty = false;
        return true;
    }

    void stampMutationEpoch(long epoch) {
        this.mutationEpoch = epoch;
    }

    boolean claimDirtyEnqueue() {
        return dirtyQueued.compareAndSet(false, true);
    }

    void releaseDirtyEnqueue() {
        dirtyQueued.set(false);
    }

    void attachContainer(ContainerHandle inv) {
        ContainerHandle prev = activeContainer.getAndSet(inv);
        this.furnaceLit = inv.isLit();
        if (prev != null && prev != inv) prev.invalidateAndFreeze();
    }

    @Nullable ContainerHandle claimAnyContainer() {
        this.furnaceLit = false;
        return activeContainer.getAndSet(null);
    }

    void freezeContainer() {
        this.furnaceLit = false;
        ContainerHandle inv = activeContainer.getAndSet(null);
        if (inv != null) inv.invalidateAndFreeze();
    }

    void syncContainerBlobIfDirty() {
        if (!consumeContainerBlobDirty()) return;
        ContainerHandle inv = activeContainer.get();
        if (inv == null || inv.isFrozen() || containerStage != stage) return;
        byte[] serialized = OneBlockContainerVault.isEmpty(inv) ? EMPTY_BLOB : inv.serializeAsBytes();
        updateContainerState(stage, serialized);
    }

    synchronized ProgressRecord snapshotDirect() {
        return new ProgressRecord(islandId, playerId, minedCount, stage, containerStage, containerBlob);
    }
}
