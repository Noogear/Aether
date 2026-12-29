package com.aether.engine.virtualblock;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.bukkit.plugin.Plugin;

import java.util.List;

/**
 * Same-thread physical drop and experience spawner placing items directly above a virtual block
 * anchor with O(1) session-cached stack merging, owner pickup targeting, and optional viewer isolation.
 */
@TickThreadOnly
final class VirtualDropSpawner {

    private static final double DROP_Y_OFFSET = 1.08D;
    private static final double EXP_Y_OFFSET = 1.15D;
    private static final double DROP_UPWARD_VELOCITY = 0.16D;
    private static final double EXP_UPWARD_VELOCITY = 0.12D;
    private static final int PICKUP_DELAY_TICKS = 4;

    private VirtualDropSpawner() {}

    static void spawnDrops(
            Plugin hostPlugin,
            ServerPlayer player,
            ServerLevel level,
            BlockPos pos,
            VirtualBlockSessionState state,
            List<ItemStack> drops,
            int exp,
            boolean privateDrops
    ) {
        TickThread.ensureTickThread(level, pos, "Cannot spawn virtual block drops off owning region thread");
        for (int i = 0, n = drops.size(); i < n; i++) {
            ItemStack stack = drops.get(i);
            if (!stack.isEmpty()) {
                spawnOrMergeItem(hostPlugin, player, level, pos, state, stack.copy(), privateDrops);
            }
        }
        if (exp > 0) {
            spawnOrMergeExp(hostPlugin, player, level, pos, state, exp, privateDrops);
        }
    }

    private static void spawnOrMergeItem(
            Plugin hostPlugin,
            ServerPlayer player,
            ServerLevel level,
            BlockPos pos,
            VirtualBlockSessionState state,
            ItemStack incoming,
            boolean privateDrops
    ) {
        while (!incoming.isEmpty()) {
            ItemEntity existing = state.findMergeableDrop(level, pos, player.getUUID(), incoming);
            if (existing != null) {
                ItemStack current = existing.getItem();
                int transfer = Math.min(incoming.getCount(), current.getMaxStackSize() - current.getCount());
                if (transfer > 0) {
                    existing.setItem(current.copyWithCount(current.getCount() + transfer));
                    existing.age = 0;
                    incoming.shrink(transfer);
                    continue;
                }
            }
            spawnFreshItem(hostPlugin, player, level, pos, state, incoming, privateDrops);
            return;
        }
    }

    private static void spawnFreshItem(
            Plugin hostPlugin,
            ServerPlayer player,
            ServerLevel level,
            BlockPos pos,
            VirtualBlockSessionState state,
            ItemStack stack,
            boolean privateDrops
    ) {
        double x = pos.getX() + 0.5D;
        double y = pos.getY() + DROP_Y_OFFSET;
        double z = pos.getZ() + 0.5D;
        ItemEntity entity = new ItemEntity(level, x, y, z, stack.copy(), 0.0D, DROP_UPWARD_VELOCITY, 0.0D);
        entity.setTarget(player.getUUID());
        entity.setPickUpDelay(PICKUP_DELAY_TICKS);
        if (privateDrops) {
            entity.getBukkitEntity().setVisibleByDefault(false);
        }
        if (level.addFreshEntity(entity)) {
            if (privateDrops) {
                player.getBukkitEntity().showEntity(hostPlugin, entity.getBukkitEntity());
            }
            state.recordDrop(entity);
        }
    }

    private static void spawnOrMergeExp(
            Plugin hostPlugin,
            ServerPlayer player,
            ServerLevel level,
            BlockPos pos,
            VirtualBlockSessionState state,
            int exp,
            boolean privateDrops
    ) {
        ExperienceOrb existing = state.findMergeableExp(level, pos);
        if (existing != null) {
            existing.setValue(existing.getValue() + exp);
            return;
        }
        Vec3 spawnPos = new Vec3(pos.getX() + 0.5D, pos.getY() + EXP_Y_OFFSET, pos.getZ() + 0.5D);
        ExperienceOrb orb = new ExperienceOrb(
                level, spawnPos, new Vec3(0.0D, EXP_UPWARD_VELOCITY, 0.0D), exp,
                org.bukkit.entity.ExperienceOrb.SpawnReason.BLOCK_BREAK, player, null
        );
        if (privateDrops) {
            orb.getBukkitEntity().setVisibleByDefault(false);
        }
        if (level.addFreshEntity(orb)) {
            if (privateDrops) {
                player.getBukkitEntity().showEntity(hostPlugin, orb.getBukkitEntity());
            }
            state.recordExp(orb);
        }
    }
}
