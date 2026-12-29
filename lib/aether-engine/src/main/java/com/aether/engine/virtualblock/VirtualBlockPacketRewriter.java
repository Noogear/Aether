package com.aether.engine.virtualblock;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.VirtualBlockAccess;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import it.unimi.dsi.fastutil.shorts.Short2ObjectMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Netty-thread-safe packet interceptor implementing {@link VirtualBlockAccess} with lock-free
 * outbound masking and native-queue inbound wrapping.
 */
@NettyThreadSafe
final class VirtualBlockPacketRewriter implements VirtualBlockAccess {

    private final VirtualBlockRegistry registry;
    private final SessionRegistry sessions;
    private final SessionKey<VirtualBlockSessionState> sessionKey;
    private final VirtualBlockHandler handler;

    VirtualBlockPacketRewriter(
            VirtualBlockRegistry registry,
            SessionRegistry sessions,
            SessionKey<VirtualBlockSessionState> sessionKey,
            VirtualBlockHandler handler
    ) {
        this.registry = registry;
        this.sessions = sessions;
        this.sessionKey = sessionKey;
        this.handler = handler;
    }

    @Override
    @HotPath
    public boolean hasAnchors() {
        return registry.hasAnchors();
    }

    @Override
    @HotPath
    public @Nullable Packet<ServerGamePacketListener> interceptPlayerAction(
            @Nullable UUID worldId, @Nullable UUID playerId, ServerboundPlayerActionPacket packet
    ) {
        if (worldId == null || !registry.hasAnchors()) return null;
        var action = packet.getAction();
        if (action != ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK
                && action != ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK
                && action != ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK) {
            return null;
        }
        BlockPos pos = packet.getPos();
        if (registry.find(worldId, pos.getX(), pos.getY(), pos.getZ()) == null) return null;
        return handler.wrapAction(packet);
    }

    @Override
    @HotPath
    public @Nullable Packet<ServerGamePacketListener> interceptUseItemOn(
            @Nullable UUID worldId, @Nullable UUID playerId, ServerboundUseItemOnPacket packet
    ) {
        if (worldId == null || !registry.hasAnchors()) return null;
        BlockPos pos = packet.hitResult().getBlockPos();
        if (registry.find(worldId, pos.getX(), pos.getY(), pos.getZ()) == null) return null;
        return handler.wrapUse(packet);
    }

    @Override
    @HotPath
    public ClientboundBlockUpdatePacket rewriteBlockUpdate(
            @Nullable UUID worldId, @Nullable UUID playerId, @Nullable Player viewer,
            ClientboundBlockUpdatePacket packet
    ) {
        if (worldId == null || playerId == null || !packet.getBlockState().is(Blocks.BEDROCK)) return packet;
        BlockPos pos = packet.getPos();
        BlockState mask = resolveState(worldId, pos.getX(), pos.getY(), pos.getZ(), playerId, viewer);
        return mask != null ? new ClientboundBlockUpdatePacket(pos, mask) : packet;
    }

    @Override
    @HotPath
    public ClientboundSectionBlocksUpdatePacket rewriteSectionUpdate(
            @Nullable UUID worldId, @Nullable UUID playerId, @Nullable Player viewer,
            ClientboundSectionBlocksUpdatePacket packet
    ) {
        if (worldId == null || playerId == null || !registry.hasWorldAnchors(worldId)) return packet;
        if (!sectionContainsRegisteredBedrock(worldId, packet)) return packet;
        SectionPos[] secPos = {null};
        Short2ObjectMap<BlockState> updates = new Short2ObjectOpenHashMap<>();
        boolean[] modified = {false};
        packet.runUpdates((pos, state) -> {
            if (secPos[0] == null) secPos[0] = SectionPos.of(pos);
            BlockState out = state;
            if (state.is(Blocks.BEDROCK)) {
                BlockState mask = resolveState(worldId, pos.getX(), pos.getY(), pos.getZ(), playerId, viewer);
                if (mask != null) {
                    out = mask;
                    modified[0] = true;
                }
            }
            updates.put(SectionPos.sectionRelativePos(pos), out);
        });
        return modified[0] ? new ClientboundSectionBlocksUpdatePacket(secPos[0], updates) : packet;
    }

    private boolean sectionContainsRegisteredBedrock(UUID worldId, ClientboundSectionBlocksUpdatePacket packet) {
        boolean[] checkedChunk = {false};
        VirtualBlockRegistry.AnchorSlice[] slice = {null};
        boolean[] hit = {false};
        packet.runUpdates((pos, state) -> {
            if (hit[0]) return;
            if (!checkedChunk[0]) {
                checkedChunk[0] = true;
                slice[0] = registry.chunkSlice(worldId, pos.getX() >> 4, pos.getZ() >> 4);
            }
            VirtualBlockRegistry.AnchorSlice chunk = slice[0];
            if (chunk != null && state.is(Blocks.BEDROCK)
                    && chunk.find(PackedPos.packBlock(pos.getX(), pos.getY(), pos.getZ())) != null) {
                hit[0] = true;
            }
        });
        return hit[0];
    }

    @Override
    @HotPath
    public ClientboundBundlePacket rewriteBundle(
            @Nullable UUID worldId, @Nullable UUID playerId, @Nullable Player viewer, ClientboundBundlePacket bundle
    ) {
        if (worldId == null || playerId == null || !registry.hasAnchors()) return bundle;
        List<Packet<? super ClientGamePacketListener>> rewritten = null;
        int index = 0;
        for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
            Packet<? super ClientGamePacketListener> next = rewriteBundleSub(worldId, playerId, viewer, sub);
            if (rewritten != null) rewritten.add(next);
            else if (next != sub) rewritten = copyBundlePrefix(bundle, index, next);
            index++;
        }
        return rewritten != null ? new ClientboundBundlePacket(rewritten) : bundle;
    }

    @Override
    @HotPath
    public void collectChunkOverlays(
            @Nullable UUID worldId, @Nullable UUID playerId, @Nullable Player viewer,
            int chunkX, int chunkZ, List<ClientboundBlockUpdatePacket> out
    ) {
        if (worldId == null || playerId == null) return;
        VirtualBlockRegistry.AnchorSlice slice = registry.chunkSlice(worldId, chunkX, chunkZ);
        if (slice == null) return;
        long[] positions = slice.positions();
        VirtualBlockProvider[] providers = slice.providers();
        for (int i = 0; i < positions.length; i++) {
            long packed = positions[i];
            int x = PackedPos.blockX(packed);
            int y = PackedPos.blockY(packed);
            int z = PackedPos.blockZ(packed);
            BlockData data = providers[i].resolveMask(worldId, x, y, z, playerId, viewer);
            if (data != null) {
                out.add(new ClientboundBlockUpdatePacket(new BlockPos(x, y, z), VirtualBlockHandler.toBlockState(data)));
            }
        }
    }

    @Override
    public void onWorldReset(@Nullable UUID playerId) {
        if (playerId == null) return;
        AetherSession session = sessions.find(playerId);
        if (session == null) return;
        VirtualBlockSessionState state = session.get(sessionKey);
        if (state != null) state.clearMining();
    }

    private Packet<? super ClientGamePacketListener> rewriteBundleSub(
            UUID worldId, UUID playerId, @Nullable Player viewer, Packet<? super ClientGamePacketListener> sub
    ) {
        if (sub instanceof ClientboundBlockUpdatePacket block) {
            return rewriteBlockUpdate(worldId, playerId, viewer, block);
        }
        if (sub instanceof ClientboundSectionBlocksUpdatePacket section) {
            return rewriteSectionUpdate(worldId, playerId, viewer, section);
        }
        return sub;
    }

    private @Nullable BlockState resolveState(
            UUID worldId, int x, int y, int z, UUID viewerId, @Nullable Player viewer
    ) {
        VirtualBlockProvider provider = registry.find(worldId, x, y, z);
        if (provider == null) return null;
        BlockData data = provider.resolveMask(worldId, x, y, z, viewerId, viewer);
        return data != null ? VirtualBlockHandler.toBlockState(data) : null;
    }

    private static List<Packet<? super ClientGamePacketListener>> copyBundlePrefix(
            ClientboundBundlePacket bundle, int replacedIndex, Packet<? super ClientGamePacketListener> replacement
    ) {
        List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>(replacedIndex + 4);
        int i = 0;
        for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
            if (i == replacedIndex) {
                out.add(replacement);
                break;
            }
            out.add(sub);
            i++;
        }
        return out;
    }
}
