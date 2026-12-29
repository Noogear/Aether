package com.aether.engine.internal;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * Engine-internal bridge connecting {@code ProtocolPipeline} to {@code VirtualBlockService} for
 * lock-free outbound block masking and native-queue inbound break and use interception.
 */
@NettyThreadSafe
public interface VirtualBlockAccess {

    /** Internal capability registered by {@code ProtocolPipeline} for binding a {@link VirtualBlockAccess} hook. */
    @FunctionalInterface
    interface Binder {
        Registration bind(VirtualBlockAccess access);
    }

    @HotPath
    boolean hasAnchors();

    @HotPath
    @Nullable Packet<ServerGamePacketListener> interceptPlayerAction(
            @Nullable UUID worldId, @Nullable UUID playerId, ServerboundPlayerActionPacket packet
    );

    @HotPath
    @Nullable Packet<ServerGamePacketListener> interceptUseItemOn(
            @Nullable UUID worldId, @Nullable UUID playerId, ServerboundUseItemOnPacket packet
    );

    @HotPath
    ClientboundBlockUpdatePacket rewriteBlockUpdate(
            @Nullable UUID worldId, @Nullable UUID playerId, @Nullable Player viewer, ClientboundBlockUpdatePacket packet
    );

    @HotPath
    ClientboundSectionBlocksUpdatePacket rewriteSectionUpdate(
            @Nullable UUID worldId, @Nullable UUID playerId, @Nullable Player viewer,
            ClientboundSectionBlocksUpdatePacket packet
    );

    @HotPath
    ClientboundBundlePacket rewriteBundle(
            @Nullable UUID worldId, @Nullable UUID playerId, @Nullable Player viewer, ClientboundBundlePacket bundle
    );

    @HotPath
    void collectChunkOverlays(
            @Nullable UUID worldId, @Nullable UUID playerId, @Nullable Player viewer,
            int chunkX, int chunkZ, List<ClientboundBlockUpdatePacket> out
    );

    void onWorldReset(@Nullable UUID playerId);
}
