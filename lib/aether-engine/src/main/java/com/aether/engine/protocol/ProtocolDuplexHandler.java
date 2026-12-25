package com.aether.engine.protocol;

import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.engine.internal.ContainerClickRing;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Netty-thread-confined {@link ChannelDuplexHandler} driven by {@link PacketDispatchTable}.
 * Performs lazy {@link ClientboundBundlePacket} unwrapping and pipeline ordering self-checks.
 */
@NettyThreadSafe
final class ProtocolDuplexHandler extends ChannelDuplexHandler {

    private static final String[] EXTERNAL_HANDLER_MARKERS = {
            "packetevents", "pe_encoder", "pe_decoder", "viaversion", "protocol_lib"
    };

    private final PacketDispatchTable dispatch;
    private final SessionInternalAccess sessions;
    private final Supplier<@Nullable PlayerPacketObserver> observerSupplier;
    private final AtomicBoolean orderWarningFlag;
    private final @Nullable Connection connection;
    private final @Nullable UUID fixedPlayerId;
    private final @Nullable Player fixedPlayer;
    private final ContainerClickRing localClickRing = new ContainerClickRing();
    private final PacketContext packetCtx;
    private volatile @Nullable UUID cachedPlayerId;
    private volatile @Nullable Player cachedPlayer;
    private volatile @Nullable UUID lastWorldId;

    ProtocolDuplexHandler(
            PacketDispatchTable dispatch,
            SessionInternalAccess sessions,
            Supplier<@Nullable PlayerPacketObserver> observerSupplier,
            AtomicBoolean orderWarningFlag,
            @Nullable Connection connection,
            @Nullable UUID fixedPlayerId,
            @Nullable Player fixedPlayer,
            @Nullable UUID initialWorldId
    ) {
        this.dispatch = dispatch;
        this.sessions = sessions;
        this.observerSupplier = observerSupplier;
        this.orderWarningFlag = orderWarningFlag;
        this.connection = connection;
        this.fixedPlayerId = fixedPlayerId;
        this.fixedPlayer = fixedPlayer;
        this.cachedPlayerId = fixedPlayerId;
        this.cachedPlayer = fixedPlayer;
        this.lastWorldId = initialWorldId;
        this.packetCtx = new PacketContext(this);
    }

    void seedFromEntityThread(
            UUID playerId, Player player, UUID worldId,
            double x, double y, double z, float yaw, float pitch, boolean onGround
    ) {
        this.cachedPlayerId = playerId;
        this.cachedPlayer = player;
        this.lastWorldId = worldId;
        this.packetCtx.pose().seedFromEntityThread(x, y, z, yaw, pitch, onGround);
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        ctx.channel().attr(ContainerClickRing.CHANNEL_KEY).set(resolveClickRing());
        checkPipelineOrder(ctx);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        PacketHook[] hooks = dispatch.slotFor(msg.getClass()).inbound();
        if (hooks == null) {
            super.channelRead(ctx, msg);
            return;
        }
        packetCtx.reset(msg, false);
        for (int i = 0; i < hooks.length; i++) {
            hooks[i].handle(packetCtx);
            if (packetCtx.isCancelled()) {
                return;
            }
        }
        super.channelRead(ctx, packetCtx.packet());
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        PacketSlot slot = dispatch.slotFor(msg.getClass());
        if (!slot.isBundle() && !slot.hasOutbound()) {
            super.write(ctx, msg, promise);
            return;
        }
        packetCtx.clearFollowUps();
        Object outgoing = slot.isBundle()
                ? transformBundle((ClientboundBundlePacket) msg)
                : transformSingle(slot, msg);
        if (outgoing == null) {
            promise.trySuccess();
            flushFollowUps(ctx);
            return;
        }
        super.write(ctx, outgoing, promise);
        flushFollowUps(ctx);
        if (slot.isBundle()) {
            observeBundle((ClientboundBundlePacket) msg);
        } else {
            runObserveHooks(slot, msg);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        UUID playerId = resolvePlayerId();
        if (playerId != null) {
            PlayerPacketObserver obs = observerSupplier.get();
            if (obs != null) {
                obs.onPlayerDisconnected(playerId);
            }
            sessions.onChannelInactive(playerId);
        }
        super.channelInactive(ctx);
    }

    private @Nullable Object transformSingle(PacketSlot slot, Object msg) {
        PacketHook[] hooks = slot.outboundTransform();
        if (hooks == null) {
            return msg;
        }
        packetCtx.reset(msg, false);
        for (int i = 0; i < hooks.length; i++) {
            hooks[i].handle(packetCtx);
            if (packetCtx.isCancelled()) {
                return null;
            }
        }
        return packetCtx.packet();
    }

    private Object transformBundle(ClientboundBundlePacket bundle) {
        packetCtx.beginBundle();
        List<Packet<? super ClientGamePacketListener>> rewritten = null;
        int index = 0;
        for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
            Object nextSub = transformBundleEntry(sub);
            if (rewritten == null && nextSub != sub) {
                rewritten = copyBundlePrefix(bundle, index);
            }
            if (rewritten != null && nextSub != null) {
                @SuppressWarnings("unchecked")
                Packet<? super ClientGamePacketListener> cast = (Packet<? super ClientGamePacketListener>) nextSub;
                rewritten.add(cast);
            }
            index++;
        }
        for (PacketHook completer : dispatch.bundleCompleters()) {
            completer.onBundleComplete(packetCtx);
        }
        return rewritten != null ? new ClientboundBundlePacket(rewritten) : bundle;
    }

    private @Nullable Object transformBundleEntry(Packet<? super ClientGamePacketListener> sub) {
        PacketHook[] hooks = dispatch.slotFor(sub.getClass()).outboundTransform();
        if (hooks == null) {
            return sub;
        }
        packetCtx.reset(sub, true);
        for (int i = 0; i < hooks.length; i++) {
            hooks[i].handle(packetCtx);
            if (packetCtx.isCancelled()) {
                return null;
            }
        }
        return packetCtx.isReplaced() ? packetCtx.packet() : sub;
    }

    private void observeBundle(ClientboundBundlePacket bundle) {
        for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
            PacketSlot subSlot = dispatch.slotFor(sub.getClass());
            if (subSlot.outboundObserve() != null) {
                runObserveHooks(subSlot, sub);
            }
        }
    }

    private void runObserveHooks(PacketSlot slot, Object msg) {
        PacketHook[] hooks = slot.outboundObserve();
        if (hooks == null) {
            return;
        }
        packetCtx.reset(msg, false);
        for (int i = 0; i < hooks.length; i++) {
            hooks[i].handle(packetCtx);
        }
    }

    private void flushFollowUps(ChannelHandlerContext ctx) throws Exception {
        List<Object> followUps = packetCtx.followUps();
        if (followUps == null) {
            return;
        }
        try {
            for (int i = 0, n = followUps.size(); i < n; i++) {
                super.write(ctx, followUps.get(i), ctx.voidPromise());
            }
        } finally {
            packetCtx.clearFollowUps();
        }
    }

    private void checkPipelineOrder(ChannelHandlerContext ctx) {
        List<String> names = ctx.pipeline().names();
        int selfIdx = names.indexOf(ProtocolPipeline.HANDLER_NAME);
        if (selfIdx < 0) {
            return;
        }
        for (int i = 0; i < selfIdx; i++) {
            String lower = names.get(i).toLowerCase(Locale.ROOT);
            for (String marker : EXTERNAL_HANDLER_MARKERS) {
                if (lower.contains(marker)) {
                    if (orderWarningFlag.compareAndSet(false, true)) {
                        System.getLogger(ProtocolPipeline.class.getName()).log(
                                System.Logger.Level.WARNING,
                                "Aether protocol handler placed after external handler ''{0}''",
                                names.get(i)
                        );
                    }
                    return;
                }
            }
        }
    }

    private static List<Packet<? super ClientGamePacketListener>> copyBundlePrefix(
            ClientboundBundlePacket bundle, int countBefore
    ) {
        List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>(countBefore + 4);
        int i = 0;
        for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
            if (i >= countBefore) {
                break;
            }
            out.add(sub);
            i++;
        }
        return out;
    }

    ContainerClickRing resolveClickRing() {
        UUID playerId = resolvePlayerId();
        if (playerId != null) {
            ContainerClickRing sessionRing = sessions.clickRingOf(playerId);
            if (sessionRing != null) {
                return sessionRing;
            }
        }
        return localClickRing;
    }

    @Nullable Connection connection() { return connection; }

    @Nullable UUID resolvePlayerId() {
        UUID id = fixedPlayerId != null ? fixedPlayerId : cachedPlayerId;
        if (id != null) {
            return id;
        }
        if (connection != null) {
            PacketListener listener = connection.getPacketListener();
            if (listener instanceof ServerGamePacketListenerImpl game) {
                ServerPlayer sp = game.player;
                if (sp != null) {
                    id = sp.getUUID();
                    this.cachedPlayerId = id;
                    return id;
                }
            }
        }
        return null;
    }

    @Nullable Player resolveBukkitPlayer() {
        return fixedPlayer != null ? fixedPlayer : cachedPlayer;
    }

    @Nullable UUID resolveWorldId() {
        return lastWorldId;
    }

    void setLastWorldId(@Nullable UUID worldId) {
        this.lastWorldId = worldId;
    }
}
