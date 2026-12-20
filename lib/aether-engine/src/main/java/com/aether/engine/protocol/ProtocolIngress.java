package com.aether.engine.protocol;

import ca.spottedleaf.concurrentutil.map.concurrent.ints.ConcurrentChainedInt2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.core.loop.ShardedEventLoopGroup;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.world.InteractionHand;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Single shared Netty inbound interceptor installed before {@code packet_handler}.
 * Uses Paperweight 26.3's native {@link ConcurrentChainedInt2ObjectHashTable} for O(1) lock-free
 * reads and O(1) concurrent primitive-int entity route mutations without CoW table cloning.
 */
public final class ProtocolIngress implements Listener, AutoCloseable {

    private static final String HANDLER_NAME = "aether_protocol_ingress";

    private final ShardedEventLoopGroup loops;
    private final ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes =
            new ConcurrentChainedInt2ObjectHashTable<>();
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();

    public ProtocolIngress(ShardedEventLoopGroup loops) {
        this.loops = Objects.requireNonNull(loops, "loops");
    }

    public void attachPlayer(Player player) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        Connection conn = ((CraftPlayer) player).getHandle().connection.connection;
        connections.put(playerId, conn);
        installHandler(playerId, conn);
    }

    /** Attaches all currently online players (called once during host startup or reload). */
    public void attachPlayers(Iterable<? extends Player> players) {
        Objects.requireNonNull(players, "players");
        for (Player player : players) {
            attachPlayer(player);
        }
    }

    public void detachPlayer(UUID playerId) {
        Connection conn = connections.remove(playerId);
        if (conn != null) {
            removeHandler(conn);
        }
    }

    public void registerEntity(int entityId, Consumer<VirtualInteraction> handler) {
        routes.put(entityId, Objects.requireNonNull(handler, "handler"));
    }

    public void registerEntities(int[] entityIds, Consumer<VirtualInteraction> handler) {
        Objects.requireNonNull(entityIds, "entityIds");
        Objects.requireNonNull(handler, "handler");
        for (int id : entityIds) {
            routes.put(id, handler);
        }
    }

    public void unregisterEntity(int entityId) {
        routes.remove(entityId);
    }

    public void unregisterEntities(int[] entityIds) {
        Objects.requireNonNull(entityIds, "entityIds");
        for (int id : entityIds) {
            routes.remove(id);
        }
    }

    /** Applies batched additions and removals in O(K) directly against the concurrent primitive-int table. */
    public void applyRouteDiff(
            int[] addedIds,
            List<Consumer<VirtualInteraction>> addedHandlers,
            int[] removedIds
    ) {
        Objects.requireNonNull(addedIds, "addedIds");
        Objects.requireNonNull(addedHandlers, "addedHandlers");
        Objects.requireNonNull(removedIds, "removedIds");
        if (addedIds.length != addedHandlers.size()) {
            throw new IllegalArgumentException("addedIds length must match addedHandlers size");
        }
        for (int id : removedIds) {
            routes.remove(id);
        }
        for (int i = 0; i < addedIds.length; i++) {
            routes.put(addedIds[i], Objects.requireNonNull(addedHandlers.get(i), "handler"));
        }
    }

    public int trackedPlayerCount() {
        return connections.size();
    }

    public int registeredRouteCount() {
        return routes.size();
    }

    /** Package-private zero-lookup NMS connection access for {@link PacketTransport}. */
    @HotPath
    @Nullable Connection connectionOf(UUID playerId) {
        return connections.get(playerId);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        attachPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        detachPlayer(event.getPlayer().getUniqueId());
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(this);
        for (Connection conn : connections.values()) {
            removeHandler(conn);
        }
        connections.clear();
        routes.clear();
    }

    /** Package-private factory enabling deterministic Netty EmbeddedChannel unit tests. */
    ChannelInboundHandlerAdapter createInboundHandler(UUID playerId) {
        return new InboundBridge(playerId);
    }

    private void installHandler(UUID playerId, Connection conn) {
        Channel channel = conn.channel;
        if (channel == null || !channel.isActive()) {
            return;
        }
        channel.eventLoop().execute(() -> {
            var pipeline = channel.pipeline();
            if (pipeline.get(HANDLER_NAME) != null) {
                pipeline.remove(HANDLER_NAME);
            }
            if (pipeline.get(HandlerNames.PACKET_HANDLER) != null) {
                pipeline.addBefore(HandlerNames.PACKET_HANDLER, HANDLER_NAME, new InboundBridge(playerId));
            }
        });
    }

    private static void removeHandler(Connection conn) {
        Channel channel = conn.channel;
        if (channel == null || !channel.isActive()) {
            return;
        }
        channel.eventLoop().execute(() -> {
            var pipeline = channel.pipeline();
            if (pipeline.get(HANDLER_NAME) != null) {
                pipeline.remove(HANDLER_NAME);
            }
        });
    }

    @NettyThreadSafe
    private final class InboundBridge extends ChannelInboundHandlerAdapter {
        private final UUID playerId;

        private InboundBridge(UUID playerId) {
            this.playerId = playerId;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (!routes.isEmpty()) {
                if (msg instanceof ServerboundInteractPacket interact) {
                    Consumer<VirtualInteraction> target = routes.get(interact.entityId());
                    if (target != null) {
                        EquipmentSlot slot = interact.hand() == InteractionHand.MAIN_HAND
                                ? EquipmentSlot.HAND
                                : EquipmentSlot.OFF_HAND;
                        dispatch(target, new VirtualInteraction(
                                playerId, interact.entityId(), VirtualInteraction.Kind.INTERACT, slot, interact.usingSecondaryAction()
                        ));
                        return;
                    }
                } else if (msg instanceof ServerboundAttackPacket attack) {
                    Consumer<VirtualInteraction> target = routes.get(attack.entityId());
                    if (target != null) {
                        dispatch(target, new VirtualInteraction(
                                playerId, attack.entityId(), VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND, false
                        ));
                        return;
                    }
                }
            }
            super.channelRead(ctx, msg);
        }

        private void dispatch(Consumer<VirtualInteraction> target, VirtualInteraction interaction) {
            loops.executeFor(playerId, () -> target.accept(interaction));
        }
    }
}
