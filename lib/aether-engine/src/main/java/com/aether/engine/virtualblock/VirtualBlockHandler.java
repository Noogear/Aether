package com.aether.engine.virtualblock;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.virtualblock.VirtualBlockProvider.BreakContext;
import com.aether.engine.virtualblock.VirtualBlockProvider.BreakOutcome;
import com.aether.engine.virtualblock.VirtualBlockProvider.MiningProfile;
import com.aether.engine.virtualblock.VirtualBlockProvider.UseContext;
import com.aether.engine.virtualblock.VirtualBlockProvider.UseOutcome;
import com.aether.engine.virtualblock.VirtualBlockSessionState.MiningSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Tick-thread processor for intercepted virtual block break and right-click packets riding
 * Paper/Folia's native packet queue via {@link PacketUtils#ensureRunningOnSameThread}.
 */
@TickThreadOnly
final class VirtualBlockHandler {

    private static final double MAX_INTERACT_DIST_SQR = 42.25D;
    private static final float BREAK_EXHAUSTION = 0.005F;

    private final @Nullable Plugin hostPlugin;
    private final VirtualBlockRegistry registry;
    private final SessionRegistry sessions;
    private final SessionKey<VirtualBlockSessionState> sessionKey;

    VirtualBlockHandler(
            @Nullable Plugin hostPlugin,
            VirtualBlockRegistry registry,
            SessionRegistry sessions,
            SessionKey<VirtualBlockSessionState> sessionKey
    ) {
        this.hostPlugin = hostPlugin;
        this.registry = registry;
        this.sessions = sessions;
        this.sessionKey = sessionKey;
    }

    Packet<ServerGamePacketListener> wrapAction(ServerboundPlayerActionPacket original) {
        return new ActionPacket(original);
    }

    Packet<ServerGamePacketListener> wrapUse(ServerboundUseItemOnPacket original) {
        return new UsePacket(original);
    }

    void handleAction(ServerGamePacketListenerImpl game, ServerboundPlayerActionPacket pkt) {
        ServerPlayer player = game.player;
        if (player.hasDisconnected()) return;
        ServerLevel level = player.level();
        BlockPos pos = pkt.getPos();
        VirtualBlockProvider provider = registry.find(level.uuid, pos.getX(), pos.getY(), pos.getZ());
        if (provider == null) {
            game.handlePlayerAction(pkt);
            return;
        }
        int sequence = pkt.getSequence();
        if (!withinSameRegionReach(player, level, pos)
                || !provider.canBreak(level.getWorld(), pos.getX(), pos.getY(), pos.getZ(), player.getBukkitEntity())) {
            Packet<ClientGamePacketListener> clearOverride = null;
            if (pkt.getAction() == ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK) {
                VirtualBlockSessionState st = sessionState(player);
                st.clearMining();
                clearOverride = VirtualBlockMiningSpeed.buildClearOverridePacket(player, st);
            }
            sendMaskSyncAndAck(player, level, pos, provider, sequence, clearOverride);
            return;
        }
        BlockData maskData = provider.resolveAuthoritativeMask(
                level.getWorld(), pos.getX(), pos.getY(), pos.getZ(), player.getBukkitEntity()
        );
        if (maskData == null) {
            player.connection.send(new ClientboundBlockChangedAckPacket(sequence));
            return;
        }
        dispatchBreakAction(player, level, pos, pkt.getAction(), sequence, provider, maskData);
    }

    private void dispatchBreakAction(
            ServerPlayer player, ServerLevel level, BlockPos pos,
            ServerboundPlayerActionPacket.Action action, int sequence,
            VirtualBlockProvider provider, BlockData maskData
    ) {
        VirtualBlockSessionState state = sessionState(player);
        BlockState maskState = toBlockState(maskData);
        switch (action) {
            case START_DESTROY_BLOCK -> handleStartBreak(player, level, pos, sequence, provider, maskData, maskState, state);
            case ABORT_DESTROY_BLOCK -> {
                state.clearMining();
                var clearOverride = VirtualBlockMiningSpeed.buildClearOverridePacket(player, state);
                var ack = new ClientboundBlockChangedAckPacket(sequence);
                player.connection.send(clearOverride != null ? new ClientboundBundlePacket(List.of(clearOverride, ack)) : ack);
            }
            case STOP_DESTROY_BLOCK -> handleStopBreak(player, level, pos, sequence, provider, maskData, maskState, state);
            default -> player.connection.send(new ClientboundBlockChangedAckPacket(sequence));
        }
    }

    private void handleStartBreak(
            ServerPlayer player, ServerLevel level, BlockPos pos, int sequence,
            VirtualBlockProvider provider, BlockData maskData, BlockState maskState,
            VirtualBlockSessionState state
    ) {
        ItemStack held = player.getMainHandItem();
        MiningProfile profile = provider.resolveMiningProfile(
                level.getWorld(), pos.getX(), pos.getY(), pos.getZ(),
                player.getBukkitEntity(), CraftItemStack.asBukkitCopy(held)
        );
        float visualSpeed = maskState.getDestroyProgress(player, level, pos);
        float speed = VirtualBlockMiningSpeed.computeDestroyProgress(player, level, pos, maskState, profile);
        if (player.gameMode.isCreative() || speed >= 1.0F) {
            state.clearMining();
            var clearOverride = VirtualBlockMiningSpeed.buildClearOverridePacket(player, state);
            finishBreak(player, level, pos, sequence, provider, maskData, maskState, state, clearOverride);
            return;
        }
        if (profile != null) {
            VirtualBlockMiningSpeed.applyOverrideIfNeeded(player, state, visualSpeed, speed);
        } else {
            VirtualBlockMiningSpeed.clearOverrideIfActive(player, state);
        }
        long packed = PackedPos.packBlock(pos.getX(), pos.getY(), pos.getZ());
        state.setMining(new MiningSnapshot(
                level.uuid, packed, level.getGameTime(), maskState,
                player.getInventory().getSelectedSlot(), held.copy(), speed, profile
        ));
        player.connection.send(new ClientboundBlockChangedAckPacket(sequence));
    }

    private void handleStopBreak(
            ServerPlayer player, ServerLevel level, BlockPos pos, int sequence,
            VirtualBlockProvider provider, BlockData maskData, BlockState maskState,
            VirtualBlockSessionState state
    ) {
        MiningSnapshot snap = state.mining();
        state.clearMining();
        var clearOverride = VirtualBlockMiningSpeed.buildClearOverridePacket(player, state);
        long packed = PackedPos.packBlock(pos.getX(), pos.getY(), pos.getZ());
        if (snap == null || !snap.worldId().equals(level.uuid) || snap.packedPos() != packed
                || !VirtualBlockMiningSpeed.isValidBreak(player, level, pos, snap)) {
            sendSyncBundle(player, pos, maskState, sequence, clearOverride);
            return;
        }
        BlockData brokenData = CraftBlockData.createData(snap.fakeState());
        finishBreak(player, level, pos, sequence, provider, brokenData, snap.fakeState(), state, clearOverride);
    }

    private void finishBreak(
            ServerPlayer player, ServerLevel level, BlockPos pos, int sequence,
            VirtualBlockProvider provider, BlockData brokenData, BlockState brokenState,
            VirtualBlockSessionState state, @Nullable Packet<ClientGamePacketListener> clearOverride
    ) {
        boolean creative = player.gameMode.isCreative();
        ItemStack tool = player.getMainHandItem();
        ItemStack toolCopy = tool.copy();
        BreakOutcome outcome = provider.onBreak(new BreakContext(
                player.getBukkitEntity(), level.getWorld(), pos.getX(), pos.getY(), pos.getZ(),
                brokenData, CraftItemStack.asBukkitCopy(toolCopy), creative
        ));
        player.connection.send(buildBreakBundle(pos, sequence, brokenState, outcome, clearOverride));
        if (!creative) {
            applySurvivalRewards(player, level, pos, brokenState, tool, toolCopy, outcome, state);
        }
    }

    static ClientboundBundlePacket buildBreakBundle(
            BlockPos pos, int sequence, BlockState brokenState, BreakOutcome outcome,
            @Nullable Packet<ClientGamePacketListener> clearOverride
    ) {
        BlockState nextState = outcome.nextMask() != null
                ? toBlockState(outcome.nextMask())
                : Blocks.BEDROCK.defaultBlockState();
        int cap = 2 + (clearOverride != null ? 1 : 0) + (outcome.playBreakEffect() ? 1 : 0);
        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>(cap);
        if (clearOverride != null) packets.add(clearOverride);
        packets.add(new ClientboundBlockUpdatePacket(pos, nextState));
        packets.add(new ClientboundBlockChangedAckPacket(sequence));
        if (outcome.playBreakEffect()) {
            packets.add(new ClientboundLevelEventPacket(
                    LevelEvent.PARTICLES_AND_SOUND_DESTROY_BLOCK, pos, Block.getId(brokenState), false
            ));
        }
        return new ClientboundBundlePacket(packets);
    }

    private void applySurvivalRewards(
            ServerPlayer player, ServerLevel level, BlockPos pos, BlockState brokenState,
            ItemStack liveTool, ItemStack toolCopy, BreakOutcome outcome, VirtualBlockSessionState state
    ) {
        boolean canHarvest = !brokenState.requiresCorrectToolForDrops() || liveTool.isCorrectToolForDrops(brokenState);
        List<ItemStack> allDrops = collectDrops(player, level, pos, brokenState, toolCopy, canHarvest, outcome);
        int exp = outcome.customExp();
        if (outcome.includeVanillaExp() && canHarvest) {
            exp += brokenState.getBlock().getExpDrop(brokenState, level, pos, toolCopy, true);
        }
        if (hostPlugin != null && (!allDrops.isEmpty() || exp > 0)) {
            VirtualDropSpawner.spawnDrops(
                    hostPlugin, player, level, pos, state, allDrops, exp, outcome.privateDrops()
            );
        }
        liveTool.mineBlock(level, brokenState, pos, player);
        player.causeFoodExhaustion(BREAK_EXHAUSTION);
    }

    private static List<ItemStack> collectDrops(
            ServerPlayer player, ServerLevel level, BlockPos pos, BlockState brokenState,
            ItemStack toolCopy, boolean canHarvest, BreakOutcome outcome
    ) {
        List<ItemStack> result = new ArrayList<>(outcome.customDrops().size() + 2);
        if (outcome.includeVanillaDrops() && canHarvest) {
            LootParams.Builder loot = new LootParams.Builder(level)
                    .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(pos))
                    .withParameter(LootContextParams.TOOL, toolCopy)
                    .withOptionalParameter(LootContextParams.THIS_ENTITY, player)
                    .withParameter(LootContextParams.BLOCK_STATE, brokenState);
            result.addAll(brokenState.getDrops(loot));
        }
        for (int i = 0, n = outcome.customDrops().size(); i < n; i++) {
            ItemStack nms = EngineInternals.toNmsCopy(outcome.customDrops().get(i));
            if (!nms.isEmpty()) result.add(nms);
        }
        return result;
    }

    void handleUse(ServerGamePacketListenerImpl game, ServerboundUseItemOnPacket pkt) {
        ServerPlayer player = game.player;
        if (player.hasDisconnected()) return;
        ServerLevel level = player.level();
        BlockPos pos = pkt.hitResult().getBlockPos();
        VirtualBlockProvider provider = registry.find(level.uuid, pos.getX(), pos.getY(), pos.getZ());
        if (provider == null || !withinSameRegionReach(player, level, pos)) {
            game.handleUseItemOn(pkt);
            return;
        }
        BlockData maskData = provider.resolveAuthoritativeMask(
                level.getWorld(), pos.getX(), pos.getY(), pos.getZ(), player.getBukkitEntity()
        );
        if (maskData == null) {
            game.handleUseItemOn(pkt);
            return;
        }
        EquipmentSlot hand = pkt.hand() == InteractionHand.MAIN_HAND ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        BlockFace face = VirtualBlockMiningSpeed.toBlockFace(pkt.hitResult().getDirection());
        UseOutcome outcome = provider.onUse(new UseContext(
                player.getBukkitEntity(), level.getWorld(), pos.getX(), pos.getY(), pos.getZ(),
                maskData, hand, face, player.isShiftKeyDown()
        ));
        if (outcome == UseOutcome.CONSUMED) {
            player.connection.send(new ClientboundBlockChangedAckPacket(pkt.sequence()));
            return;
        }
        game.handleUseItemOn(pkt);
    }

    private VirtualBlockSessionState sessionState(ServerPlayer player) {
        AetherSession session = sessions.find(player.getUUID());
        return session != null ? session.getOrCreate(sessionKey) : new VirtualBlockSessionState();
    }

    private static void sendMaskSyncAndAck(
            ServerPlayer player, ServerLevel level, BlockPos pos, VirtualBlockProvider provider,
            int sequence, @Nullable Packet<ClientGamePacketListener> clearOverride
    ) {
        BlockData mask = provider.resolveAuthoritativeMask(
                level.getWorld(), pos.getX(), pos.getY(), pos.getZ(), player.getBukkitEntity()
        );
        sendSyncBundle(player, pos, mask != null ? toBlockState(mask) : null, sequence, clearOverride);
    }

    private static void sendSyncBundle(
            ServerPlayer player, BlockPos pos, @Nullable BlockState maskState,
            int sequence, @Nullable Packet<ClientGamePacketListener> clearOverride
    ) {
        var ack = new ClientboundBlockChangedAckPacket(sequence);
        if (maskState == null && clearOverride == null) {
            player.connection.send(ack);
            return;
        }
        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>(3);
        if (clearOverride != null) packets.add(clearOverride);
        if (maskState != null) packets.add(new ClientboundBlockUpdatePacket(pos, maskState));
        packets.add(ack);
        player.connection.send(new ClientboundBundlePacket(packets));
    }

    private static boolean withinSameRegionReach(ServerPlayer player, ServerLevel level, BlockPos pos) {
        if (!player.isWithinBlockInteractionRange(pos, 1.0D)) return false;
        double dx = (pos.getX() + 0.5D) - player.getX();
        double dy = (pos.getY() + 0.5D) - (player.getY() + player.getEyeHeight());
        double dz = (pos.getZ() + 0.5D) - player.getZ();
        if (dx * dx + dy * dy + dz * dz > MAX_INTERACT_DIST_SQR) return false;
        return TickThread.isTickThreadFor(level, pos);
    }

    static BlockState toBlockState(BlockData data) {
        return ((CraftBlockData) data).getState();
    }

    private final class ActionPacket implements Packet<ServerGamePacketListener> {
        private final ServerboundPlayerActionPacket original;

        ActionPacket(ServerboundPlayerActionPacket original) {
            this.original = original;
        }

        @Override
        public PacketType<? extends Packet<ServerGamePacketListener>> type() {
            return original.type();
        }

        @Override
        public void handle(ServerGamePacketListener listener) {
            if (!(listener instanceof ServerGamePacketListenerImpl game)) return;
            PacketUtils.ensureRunningOnSameThread(this, listener, game.player.level());
            handleAction(game, original);
        }
    }

    private final class UsePacket implements Packet<ServerGamePacketListener> {
        private final ServerboundUseItemOnPacket original;

        UsePacket(ServerboundUseItemOnPacket original) {
            this.original = original;
        }

        @Override
        public PacketType<? extends Packet<ServerGamePacketListener>> type() {
            return original.type();
        }

        @Override
        public void handle(ServerGamePacketListener listener) {
            if (!(listener instanceof ServerGamePacketListenerImpl game)) return;
            PacketUtils.ensureRunningOnSameThread(this, listener, game.player.level());
            handleUse(game, original);
        }
    }
}
