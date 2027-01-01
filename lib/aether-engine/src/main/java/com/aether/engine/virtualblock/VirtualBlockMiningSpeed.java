package com.aether.engine.virtualblock;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.virtualblock.VirtualBlockProvider.MiningProfile;
import com.aether.engine.virtualblock.VirtualBlockSessionState.MiningSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.block.BlockFace;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Custom block destroy-progress calculator and transient packet-only {@code BLOCK_BREAK_SPEED}
 * scaler for {@link VirtualBlockHandler}. Keeps vanilla blocks on the direct path without
 * extra attribute packets and scales client crack animations for custom blocks without tick loops.
 */
@TickThreadOnly
final class VirtualBlockMiningSpeed {

    private static final float MIN_BREAK_PROGRESS = 0.7F;
    private static final float SCALE_EPSILON = 0.0005F;
    private static final double MIN_SCALE = 0.001D;
    private static final double MAX_SCALE = 1024.0D;
    private static final Identifier BREAK_SPEED_MODIFIER_ID =
            Identifier.fromNamespaceAndPath("aether", "virtual_block_break_speed");

    private VirtualBlockMiningSpeed() {}

    static float computeDestroyProgress(
            ServerPlayer player, ServerLevel level, BlockPos pos,
            BlockState visualState, @Nullable MiningProfile profile
    ) {
        if (profile == null) {
            return visualState.getDestroyProgress(player, level, pos);
        }
        float hardness = profile.hardness();
        if (hardness < 0.0F) return 0.0F;
        if (hardness == 0.0F) return 1.0F;
        BlockState serverState = VirtualBlockHandler.toBlockState(profile.serverBlockData());
        float speed = resolveEffectiveToolSpeed(player, serverState, profile);
        int divisor = (!profile.requireCorrectTool() || profile.correctTool()) ? 30 : 100;
        return Math.max(0.0F, speed / hardness / divisor);
    }

    static boolean isValidBreak(ServerPlayer player, ServerLevel level, BlockPos pos, MiningSnapshot snap) {
        if (player.getInventory().getSelectedSlot() != snap.startSlot()) return false;
        if (!ItemStack.isSameItemSameComponents(player.getMainHandItem(), snap.startTool())) return false;
        float nowSpeed = computeDestroyProgress(player, level, pos, snap.fakeState(), snap.profile());
        float minSpeed = Math.min(snap.startSpeed(), nowSpeed);
        long elapsed = Math.max(1L, level.getGameTime() - snap.startTick() + 1L);
        return elapsed * minSpeed >= MIN_BREAK_PROGRESS;
    }

    static boolean applyOverrideIfNeeded(
            ServerPlayer player, VirtualBlockSessionState state, float visualSpeed, float targetSpeed
    ) {
        double ratio = computeScaleRatio(visualSpeed, targetSpeed);
        if (Double.isNaN(ratio)) {
            clearOverrideIfActive(player, state);
            return false;
        }
        AttributeInstance real = player.getAttribute(Attributes.BLOCK_BREAK_SPEED);
        if (real == null) return false;
        AttributeInstance synthetic = new AttributeInstance(Attributes.BLOCK_BREAK_SPEED, ignored -> {});
        synthetic.replaceFrom(real);
        synthetic.addTransientModifier(new AttributeModifier(
                BREAK_SPEED_MODIFIER_ID, ratio - 1.0D, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL
        ));
        player.connection.send(new ClientboundUpdateAttributesPacket(player.getId(), List.of(synthetic)));
        state.markBreakSpeedScaled();
        return true;
    }

    static @Nullable Packet<ClientGamePacketListener> buildClearOverridePacket(
            ServerPlayer player, VirtualBlockSessionState state
    ) {
        if (!state.consumeBreakSpeedScaled() || player.hasDisconnected()) return null;
        AttributeInstance real = player.getAttribute(Attributes.BLOCK_BREAK_SPEED);
        return real != null ? new ClientboundUpdateAttributesPacket(player.getId(), List.of(real)) : null;
    }

    static void clearOverrideIfActive(ServerPlayer player, VirtualBlockSessionState state) {
        Packet<ClientGamePacketListener> packet = buildClearOverridePacket(player, state);
        if (packet != null) player.connection.send(packet);
    }

    static double computeScaleRatio(float visualSpeed, float targetSpeed) {
        if (visualSpeed <= 0.0F || targetSpeed < 0.0F || Math.abs(targetSpeed - visualSpeed) <= SCALE_EPSILON) {
            return Double.NaN;
        }
        return Math.clamp((double) targetSpeed / (double) visualSpeed, MIN_SCALE, MAX_SCALE);
    }

    private static float resolveEffectiveToolSpeed(
            ServerPlayer player, BlockState serverState, MiningProfile profile
    ) {
        float raw = player.getDestroySpeed(serverState);
        ItemStack held = player.getMainHandItem();
        if (profile.correctTool() && held.getDestroySpeed(serverState) <= 1.0F) {
            Tool tool = held.get(DataComponents.TOOL);
            if (tool != null) {
                float bestRule = maxToolRuleSpeed(tool);
                if (bestRule > 1.0F) raw *= bestRule;
            }
        } else if (!profile.correctTool() && profile.incorrectToolSpeed() > 0.0F) {
            raw *= profile.incorrectToolSpeed();
        }
        return raw;
    }

    private static float maxToolRuleSpeed(Tool tool) {
        float best = tool.defaultMiningSpeed();
        List<Tool.Rule> rules = tool.rules();
        for (int i = 0, n = rules.size(); i < n; i++) {
            var speedOpt = rules.get(i).speed();
            if (speedOpt.isPresent() && speedOpt.get() > best) {
                best = speedOpt.get();
            }
        }
        return best;
    }

    static BlockFace toBlockFace(Direction dir) {
        return switch (dir) {
            case UP -> BlockFace.UP;
            case DOWN -> BlockFace.DOWN;
            case NORTH -> BlockFace.NORTH;
            case SOUTH -> BlockFace.SOUTH;
            case EAST -> BlockFace.EAST;
            case WEST -> BlockFace.WEST;
        };
    }
}
