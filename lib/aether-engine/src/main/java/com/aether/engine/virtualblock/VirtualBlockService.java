package com.aether.engine.virtualblock;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.internal.VirtualBlockAccess;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import net.kyori.adventure.text.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Shared platform service managing per-viewer packet-masked virtual blocks anchored on real
 * server-side bedrock blocks, with same-thread mining settlement and drop merging.
 */
@ThreadSafe
public final class VirtualBlockService implements AutoCloseable {

    private final ProtocolPipeline pipeline;
    private final VirtualBlockRegistry registry = new VirtualBlockRegistry();
    private final SessionKey<VirtualBlockSessionState> sessionKey;
    private final VirtualBlockPacketRewriter rewriter;
    private final Registration pipelineReg;

    public VirtualBlockService(Plugin hostPlugin, ProtocolPipeline pipeline, SessionRegistry sessions) {
        this(Objects.requireNonNull(hostPlugin, "hostPlugin"), pipeline, sessions, true);
    }

    VirtualBlockService(@Nullable Plugin hostPlugin, ProtocolPipeline pipeline, SessionRegistry sessions, boolean testMode) {
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        Objects.requireNonNull(sessions, "sessions");
        this.sessionKey = sessions.keys().register(
                "aether:virtual_block_state",
                session -> new VirtualBlockSessionState(),
                VirtualBlockSessionState::clearMining,
                false
        );
        VirtualBlockHandler handler = new VirtualBlockHandler(hostPlugin, registry, sessions, sessionKey);
        this.rewriter = new VirtualBlockPacketRewriter(registry, sessions, sessionKey, handler);
        this.pipelineReg = sessions.requireCapability(VirtualBlockAccess.Binder.class).bind(rewriter);
    }

    /** Registers a virtual block anchor at {@code (worldId, x, y, z)} and returns a cleanup handle. */
    public Registration register(UUID worldId, int x, int y, int z, VirtualBlockProvider provider) {
        return registry.register(worldId, x, y, z, provider);
    }

    /** Unregisters the virtual block anchor at {@code (worldId, x, y, z)} regardless of provider. */
    public boolean unregister(UUID worldId, int x, int y, int z) {
        return registry.unregister(worldId, x, y, z, null);
    }

    /** Returns the count of currently registered virtual block anchors across all worlds. */
    public int anchorCount() {
        return registry.anchorCount();
    }

    /** Pushes the current per-viewer disguise (or bedrock if unregistered) directly to {@code viewer}. */
    @TickThreadOnly
    public void refreshBlock(Player viewer, World world, int x, int y, int z) {
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(world, "world");
        ServerPlayer nms = ((CraftPlayer) viewer).getHandle();
        TickThread.ensureTickThread(nms, "Cannot refresh virtual block off entity tick thread");
        VirtualBlockProvider provider = registry.find(world.getUID(), x, y, z);
        BlockData mask = provider != null
                ? provider.resolveAuthoritativeMask(world, x, y, z, viewer)
                : null;
        BlockState state = mask != null ? VirtualBlockHandler.toBlockState(mask) : Blocks.BEDROCK.defaultBlockState();
        nms.connection.send(new ClientboundBlockUpdatePacket(new BlockPos(x, y, z), state));
    }

    /**
     * Pushes a replacement disguise and personal block-break particle/sound feedback to {@code viewer}
     * on the viewer's tick thread (for example after emptying a virtual container block).
     */
    @TickThreadOnly
    public void sendAdvanceFeedback(
            Player viewer, int x, int y, int z, BlockData brokenMask, @Nullable BlockData nextMask
    ) {
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(brokenMask, "brokenMask");
        ServerPlayer nms = ((CraftPlayer) viewer).getHandle();
        TickThread.ensureTickThread(nms, "Cannot send virtual block feedback off entity tick thread");
        BlockPos pos = new BlockPos(x, y, z);
        BlockState nextState = nextMask != null
                ? VirtualBlockHandler.toBlockState(nextMask)
                : Blocks.BEDROCK.defaultBlockState();
        nms.connection.send(new ClientboundBundlePacket(List.of(
                new ClientboundBlockUpdatePacket(pos, nextState),
                new ClientboundLevelEventPacket(
                        LevelEvent.PARTICLES_AND_SOUND_DESTROY_BLOCK, pos,
                        Block.getId(VirtualBlockHandler.toBlockState(brokenMask)), false
                )
        )));
    }

    /** Opens a native full-cube workstation UI anchored to a virtual block on the player's tick thread. */
    @TickThreadOnly
    public void openWorkstation(
            Player player, World world, int x, int y, int z,
            VirtualWorkstationKind kind, Component title, BooleanSupplier stageStillValid
    ) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(stageStillValid, "stageStillValid");
        VirtualWorkstationOpener.open(player, world, x, y, z, kind, title, stageStillValid);
    }

    VirtualBlockAccess access() {
        return rewriter;
    }

    @Override
    public void close() {
        pipelineReg.close();
        registry.clear();
        pipeline.sessions().keys().unregister(sessionKey);
    }
}
