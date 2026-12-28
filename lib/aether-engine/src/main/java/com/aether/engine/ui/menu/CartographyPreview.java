package com.aether.engine.ui.menu;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.AetherSession;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.MapId;
import net.kyori.adventure.text.Component;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData.MapPatch;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** A locked cartography table backed by one transient map per client, without allocating world maps. */
public final class CartographyPreview {
    // A viewer has a single open menu. Reuse the same negative ID to bound client texture storage.
    private static final int PREVIEW_ID = -0x41455448;
    private static final int SIDE = 128;

    /** Invoked on the viewer's serial shard with zoom 1 or 2. Mutate only the pixels that changed. */
    @FunctionalInterface
    public interface Renderer {
        void draw(Canvas canvas, int zoom);
    }

    /** Retains a 128 by 128 vanilla palette buffer and the bounds of the unsent rectangle. */
    public static final class Canvas {
        private final byte[] pixels = new byte[SIDE * SIDE];
        private int left, top, right = SIDE - 1, bottom = SIDE - 1;

        public void pixel(int x, int y, byte color) {
            if ((x | y) < 0 || x >= SIDE || y >= SIDE) throw new IndexOutOfBoundsException("Map pixel");
            int index = y * SIDE + x;
            if (pixels[index] == color) return;
            pixels[index] = color;
            left = Math.min(left, x);
            right = Math.max(right, x);
            top = Math.min(top, y);
            bottom = Math.max(bottom, y);
        }

        boolean dirty() { return right >= left; }

        void sent() {
            left = top = SIDE;
            right = bottom = -1;
        }

        MapPatch copyPatch() {
            if (!dirty()) throw new IllegalStateException("Map canvas is unchanged");
            int width = right - left + 1;
            int height = bottom - top + 1;
            byte[] patch = new byte[width * height];
            for (int row = 0; row < height; row++) {
                System.arraycopy(pixels, (top + row) * SIDE + left, patch, row * width, width);
            }
            return new MapPatch(left, top, width, height, patch);
        }
    }

    private final NativePacketAccess packets;
    private final Connection connection;
    private final AetherSession session;
    private final Renderer renderer;
    private final Canvas canvas = new Canvas();
    private volatile int zoom = 1;
    private volatile boolean closed;
    private @Nullable Registration updates;

    private CartographyPreview(NativePacketAccess packets, Connection connection, AetherSession session, Renderer renderer) {
        this.packets = packets;
        this.connection = connection;
        this.session = session;
        this.renderer = renderer;
    }

    /** Opens a preview whose zoom button, map and result slot all toggle scale. */
    @TickThreadOnly
    public static void openCartographyPreview(AetherPlugin plugin, Player viewer, Component title,
                                               Component zoomIn, Component zoomOut, Renderer renderer) {
        var sessions = plugin.get(PacketTransport.class).sessions();
        var session = sessions.findOnline(viewer);
        if (session == null) return;
        var packets = sessions.requireCapability(NativePacketAccess.class);
        var connection = packets.resolveConnection(viewer);
        if (connection == null || !session.matches(viewer, connection) || !packets.isPlayReady(connection)) return;
        var preview = new CartographyPreview(packets, connection, session, renderer);
        var map = ItemFactory.of(Material.FILLED_MAP).set(DataComponentTypes.MAP_ID, MapId.mapId(PREVIEW_ID)).name(title).build();
        var in = ItemFactory.of(Material.SPYGLASS).name(zoomIn).build();
        var out = ItemFactory.of(Material.SPYGLASS).name(zoomOut).build();
        java.util.function.Consumer<MenuClick> toggle = click -> {
            if (click.action() != MenuClick.Action.LEFT && click.action() != MenuClick.Action.RIGHT) return;
            preview.zoom = 3 - preview.zoom;
            click.session().updateSlot(1, preview.zoom == 1 ? in : out);
        };
        MenuScreen.create(MenuKind.CARTOGRAPHY_TABLE, title)
                .slot(0, map, toggle).slot(1, in, toggle).slot(2, map, toggle)
                .onClose(player -> preview.stop())
                .onOpen(menu -> {
                    if (menu.isClosed()) return;
                    try {
                        preview.start(plugin);
                    } catch (RuntimeException failure) {
                        menu.close();
                        throw failure;
                    }
                }).open(viewer);
    }

    private synchronized void start(AetherPlugin plugin) {
        if (closed) return;
        var loop = plugin.get(ShardedEventLoopGroup.class).shardFor(session.playerId());
        var ticks = loop.registerTick(4, this::update);
        updates = plugin.container().workScope().onClose(() -> {
            closed = true;
            ticks.close();
        });
        // The next registered pulse also paints a full first frame if this eager dispatch is rejected.
        loop.tryExecute(this::update);
    }

    private void update() {
        if (closed) return;
        try {
            if (!connected()) {
                stop();
                return;
            }
            renderer.draw(canvas, zoom);
            if (closed || !canvas.dirty() || !connected()) return;
            var id = new net.minecraft.world.level.saveddata.maps.MapId(PREVIEW_ID);
            var packet = new ClientboundMapItemDataPacket(id, (byte) 0, true, List.of(), canvas.copyPatch());
            if (packets.writePacket(connection, packet)) canvas.sent();
        } catch (RuntimeException failure) {
            stop();
            throw failure;
        }
    }

    private boolean connected() {
        return session.onlinePlayer() != null && session.matches(null, connection) && packets.isPlayReady(connection);
    }

    private synchronized void stop() {
        closed = true;
        if (updates != null) {
            updates.close();
            updates = null;
        }
    }
}
