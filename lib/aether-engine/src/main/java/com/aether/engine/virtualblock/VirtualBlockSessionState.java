package com.aether.engine.virtualblock;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.virtualblock.VirtualBlockProvider.MiningProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.UUID;

/**
 * Per-session mining snapshot and bounded O(1) drop/experience entity merge cache stored on
 * {@code AetherSession} via {@code SessionKey}.
 */
@ThreadSafe
final class VirtualBlockSessionState {

    private static final int DROP_RING_SIZE = 4;
    private static final double MAX_MERGE_DIST_SQR = 2.25D;
    private static final int MAX_EXP_MERGE_VALUE = 2048;

    record MiningSnapshot(
            UUID worldId,
            long packedPos,
            long startTick,
            BlockState fakeState,
            int startSlot,
            ItemStack startTool,
            float startSpeed,
            @Nullable MiningProfile profile
    ) {}

    private volatile @Nullable MiningSnapshot mining;
    private volatile boolean breakSpeedScaled;
    @SuppressWarnings("unchecked")
    private final @Nullable WeakReference<ItemEntity>[] recentDrops =
            (WeakReference<ItemEntity>[]) new WeakReference<?>[DROP_RING_SIZE];
    private int dropCursor;
    private @Nullable WeakReference<ExperienceOrb> recentExp;

    @Nullable MiningSnapshot mining() {
        return mining;
    }

    void setMining(@Nullable MiningSnapshot snapshot) {
        this.mining = snapshot;
    }

    void clearMining() {
        this.mining = null;
    }

    void markBreakSpeedScaled() {
        this.breakSpeedScaled = true;
    }

    boolean consumeBreakSpeedScaled() {
        if (!breakSpeedScaled) return false;
        breakSpeedScaled = false;
        return true;
    }

    @TickThreadOnly
    @Nullable ItemEntity findMergeableDrop(ServerLevel level, BlockPos pos, UUID ownerId, ItemStack incoming) {
        double cx = pos.getX() + 0.5D;
        double cy = pos.getY() + 1.08D;
        double cz = pos.getZ() + 0.5D;
        for (int i = 0; i < DROP_RING_SIZE; i++) {
            WeakReference<ItemEntity> ref = recentDrops[i];
            if (ref == null) continue;
            ItemEntity entity = ref.get();
            if (entity == null || !entity.isAlive() || entity.level() != level) {
                recentDrops[i] = null;
                continue;
            }
            if (isMergeableDrop(entity, cx, cy, cz, ownerId, incoming)) {
                return entity;
            }
        }
        return null;
    }

    @TickThreadOnly
    void recordDrop(ItemEntity entity) {
        recentDrops[dropCursor++ & (DROP_RING_SIZE - 1)] = new WeakReference<>(entity);
    }

    @TickThreadOnly
    @Nullable ExperienceOrb findMergeableExp(ServerLevel level, BlockPos pos) {
        WeakReference<ExperienceOrb> ref = recentExp;
        if (ref == null) return null;
        ExperienceOrb orb = ref.get();
        if (orb == null || !orb.isAlive() || orb.level() != level) {
            recentExp = null;
            return null;
        }
        double dx = orb.getX() - (pos.getX() + 0.5D);
        double dy = orb.getY() - (pos.getY() + 1.15D);
        double dz = orb.getZ() - (pos.getZ() + 0.5D);
        if (dx * dx + dy * dy + dz * dz > MAX_MERGE_DIST_SQR) return null;
        return orb.getValue() < MAX_EXP_MERGE_VALUE ? orb : null;
    }

    @TickThreadOnly
    void recordExp(ExperienceOrb orb) {
        recentExp = new WeakReference<>(orb);
    }

    private static boolean isMergeableDrop(
            ItemEntity entity, double cx, double cy, double cz, UUID ownerId, ItemStack incoming
    ) {
        if (!ownerId.equals(entity.target)) return false;
        double dx = entity.getX() - cx;
        double dy = entity.getY() - cy;
        double dz = entity.getZ() - cz;
        if (dx * dx + dy * dy + dz * dz > MAX_MERGE_DIST_SQR) return false;
        ItemStack existing = entity.getItem();
        return existing.getCount() < existing.getMaxStackSize()
                && ItemStack.isSameItemSameComponents(existing, incoming);
    }
}
