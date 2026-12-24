package com.aether.sky.addon.maps;

import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.map.BlueMapHook;
import com.aether.gameplay.map.MapColor;
import com.aether.gameplay.map.MapMarkerSetSpec;
import com.aether.gameplay.map.MapMarkerSpec.ShapeMarkerSpec;
import com.aether.gameplay.map.MapMarkerSpec.ShapeStyle;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyChangeEvent;
import com.aether.sky.api.SkyReadyEvent;
import com.aether.sky.api.SkyService;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

import java.util.List;

/** Maintains one BlueMap layer per island dimension. */
public final class MapsPlugin extends AetherPlugin {
    private static final String LAYER = "aethersky";
    private static final ShapeStyle STYLE = new ShapeStyle(MapColor.ofRgb(0x278C89), MapColor.ofRgba(0x49C4CC, 0.17F), 2, false);

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        var markers = new Markers(get(SkyService.class), get(BlueMapHook.class));
        registerListener(markers);
        ctx.scope().onClose(markers::clear);
    }

    private record Markers(SkyService sky, BlueMapHook hook) implements Listener {
        @EventHandler
        public void ready(SkyReadyEvent event) {
            var layer = MapMarkerSetSpec.of(LAYER, sky.text(null, "addons.map-label"));
            for (var world : sky.worlds()) hook.defineMarkerSet(world.getUID(), layer);
            sky.islands().forEach(this::put);
        }

        void clear() {
            for (var world : sky.worlds()) hook.removeMarkerSet(world.getUID(), LAYER);
        }

        @EventHandler
        public void changed(SkyChangeEvent event) {
            var island = event.island();
            switch (event.kind()) {
                case DELETE, PURGE -> sky.worlds().forEach(w -> hook.removeMarker(w.getUID(), LAYER, island.id().toString()));
                case CREATE, RESET, RESTORE, RESIZE, RENAME, TRANSFER, GROWTH, SETTINGS -> put(island);
                default -> {}
            }
        }

        private void put(Island island) {
            var area = island.area();
            var growth = AetherServiceHub.find(IslandGrowthService.class);
            long level = growth == null ? 0 : growth.rank(island.id()).level();
            String detail = sky.text(null, "addons.map-detail", island.owner(), level);
            String label = island.name().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            for (var world : sky.worlds()) {
                hook.putMarker(world.getUID(), LAYER, ShapeMarkerSpec.rect(island.id().toString(), label, detail,
                        area.minX(), area.minZ(), area.maxX() + 1, area.maxZ() + 1, area.baseY(), STYLE));
            }
        }
    }
}
