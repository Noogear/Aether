package com.aether.sky.addon.decor;

import com.aether.core.config.YamlLoader;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DecorPluginTest {
    @Test
    void explicitEmptyPlaceholderListDisablesBundledPublicFields() {
        var bundled = YamlLoader.loadResource(getClass(), "/config.yml").section("hologram");
        assertEquals(HologramStyle.CODEC.decodeOrThrow(bundled).allowed(), HologramStyle.DEFAULT.allowed());
        var empty = HologramStyle.CODEC.decodeOrThrow(YamlLoader.parseString("allowed-placeholders: []"));
        assertTrue(empty.allowed().isEmpty());
        assertNull(empty.dynamic("%player_name%"));
    }

    @Test
    void onlyGuidesCanUseAnEmptyDefaultLabel() {
        var cfg = new DecorPlugin.Config(32, 0, 8, false, Set.of(DecorPlugin.Action.values()), HologramStyle.DEFAULT);
        DecorPlugin.validateFields(cfg, DecorPlugin.Action.INTRO, "", "", "");
        assertThrows(SkyProblem.class, () -> DecorPlugin.validateFields(cfg, DecorPlugin.Action.TEXT, "", "", ""));
        assertThrows(SkyProblem.class, () -> DecorPlugin.validateFields(cfg, DecorPlugin.Action.MENU, "123456789", "", ""));
        assertThrows(SkyProblem.class, () -> DecorPlugin.validateFields(cfg, DecorPlugin.Action.TRAVEL, "a\nb", "", ""));
    }

    @Test
    void restoreDoesNotEagerlySpawnEmptyIslandAndLifecycleClearsStateCleanly() {
        UUID islandId = UUID.randomUUID();
        var island = new Island(islandId, UUID.randomUUID(), "home",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        Set<UUID> occupied = new java.util.HashSet<>();
        var sky = (SkyService) Proxy.newProxyInstance(SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                (p, m, a) -> switch (m.getName()) {
                    case "ready" -> true;
                    case "island" -> island;
                    case "occupiedIslands" -> Set.copyOf(occupied);
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        Map<UUID, Map<UUID, DecorPlugin.Element>> elements = new ConcurrentHashMap<>();
        UUID elemId = UUID.randomUUID();
        elements.computeIfAbsent(islandId, ignored -> new ConcurrentHashMap<>()).put(elemId,
                new DecorPlugin.Element(elemId, islandId, new IslandSpot("world", 0, 64, 0, 0, 0),
                        DecorPlugin.Action.TEXT, "hi", "", "", UUID.randomUUID()));
        var cfg = new DecorPlugin.Config(32, 1.4, 96, false, Set.of(DecorPlugin.Action.values()), HologramStyle.DEFAULT);
        var scenes = new DecorScenes(null, sky, elements, () -> cfg);

        // RESTORE with no online players must keep lazy spawning intact (markSpawned returns true -> wasn't spawned).
        scenes.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.RESTORE, null));
        assertTrue(scenes.markSpawned(islandId));

        occupied.add(islandId);
        scenes.sweepIdle();
        scenes.sweepIdle();
        assertFalse(scenes.markSpawned(islandId));
        occupied.clear();
        scenes.sweepIdle();
        scenes.sweepIdle();
        assertTrue(scenes.markSpawned(islandId));

        // DELETE hides and unmarks spawned without removing DB-backed memory elements (for undelete).
        scenes.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.DELETE, null));
        assertTrue(elements.containsKey(islandId));
        assertTrue(scenes.markSpawned(islandId));

        // PURGE forgets both spawned flag and memory elements.
        scenes.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.PURGE, null));
        assertFalse(elements.containsKey(islandId));
        assertEquals(0, elements.size());

        // resetAll clears all elements cleanly for idempotent reload.
        elements.computeIfAbsent(islandId, ignored -> new ConcurrentHashMap<>()).put(elemId,
                new DecorPlugin.Element(elemId, islandId, new IslandSpot("world", 0, 64, 0, 0, 0),
                        DecorPlugin.Action.TEXT, "hi", "", "", UUID.randomUUID()));
        scenes.resetAll();
        assertTrue(elements.isEmpty());
    }

    @Test void disabledGuidesStayEditableButNeverResolveSkinsOnLoadOrReload() {
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "home",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        Set<UUID> occupied = new java.util.HashSet<>();
        var sky = (SkyService) Proxy.newProxyInstance(SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                (p, m, a) -> switch (m.getName()) {
                    case "island" -> island;
                    case "occupiedIslands" -> Set.copyOf(occupied);
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        var guide = new DecorPlugin.Element(UUID.randomUUID(), island.id(), new IslandSpot("world", 0, 64, 0, 0, 0),
                DecorPlugin.Action.MENU, "hi", "Alex", "", UUID.randomUUID());
        var cfg = new DecorPlugin.Config(32, 1.4, 96, true, Set.of(DecorPlugin.Action.TEXT), HologramStyle.DEFAULT);
        assertTrue(cfg.text());
        assertFalse(cfg.guides());
        var elements = Map.of(island.id(), Map.of(guide.id(), guide));
        var scenes = new DecorScenes(null, sky, elements, () -> cfg);
        scenes.placed(guide);
        assertTrue(scenes.markSpawned(island.id()));
        scenes.sweepIdle();
        scenes.sweepIdle();
        occupied.add(island.id());
        scenes.placed(guide);
        assertFalse(scenes.markSpawned(island.id()));
        scenes.rerenderSpawned();
        assertEquals(guide, elements.get(island.id()).get(guide.id()));
        scenes.shutdown();
    }

    @Test void configBakesTextStylesAndCustomSeparators() {
        var config = DecorPlugin.CONFIG_CODEC.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/config.yml")));
        assertEquals("first\nlast", config.hologram().lines("first\\nlast"));
        assertEquals(HologramStyle.DEFAULT, config.hologram());
        var style = HologramStyle.CODEC.decodeOrThrow(YamlLoader.parseString("""
                billboard: VERTICAL
                background-color: "#AABBCCDD"
                text-opacity: 141
                line-width: 128
                shadow: false
                see-through: true
                scale: 1.5
                interpolation-duration: 9
                line-separator: '|'
                placeholder-refresh-ticks: 0
                """));
        assertEquals("a\nb", style.lines("a|b"));
        assertEquals(0xAABBCCDD, style.text().backgroundArgb());
        assertEquals(141, Byte.toUnsignedInt(style.text().textOpacity()));
        assertEquals(128, style.text().lineWidth());
        assertFalse(style.text().shadow());
        assertTrue(style.text().seeThrough());
        assertEquals(1.5f, style.transform().scale().x());
        assertEquals(9, style.transform().interpolationTicks());
        assertEquals(org.bukkit.entity.Display.Billboard.VERTICAL, style.transform().billboard());
        assertNull(style.dynamic("%owner:player_name%"));
        assertThrows(IllegalArgumentException.class,
                () -> HologramStyle.CODEC.decodeOrThrow(YamlLoader.parseString("background-color: '#oops'")));
    }

    @Test void sharedHologramsResolveOnlyApprovedOwnerDataAndSkipUnchangedValues() {
        var style = HologramStyle.DEFAULT;
        assertNull(style.dynamic("%viewer:player_name%"));
        assertNull(style.dynamic("%owner:player_ip%"));
        assertNull(style.dynamic("%rel_player_name%"));
        assertNull(style.dynamic("%owner:player_ip:-%player_name%%"));
        assertNull(style.dynamic("%owner:player_name% %player_ip%"));
        var text = style.dynamic("<green>%owner:player_name%");
        assertNotNull(text);
        try (var placeholders = new PlaceholderService()) {
            var owner = (OfflinePlayer) Proxy.newProxyInstance(OfflinePlayer.class.getClassLoader(),
                    new Class<?>[]{OfflinePlayer.class}, (p, m, args) -> {
                        if (m.getName().equals("getName")) return "Alex";
                        throw new UnsupportedOperationException(m.getName());
                    });
            var suffix = new AtomicReference<>("");
            placeholders.registerNamespace(CompiledNamespace.builder("player")
                    .exact("name", who -> who.getName() + suffix.get()).build());
            var values = new String[text.placeholderCount()];
            assertTrue(text.sampleInto(placeholders, owner, null, values));
            assertEquals("Alex", SafeMiniMessage.plainText(text.renderFromValues(values)));
            assertFalse(text.sampleInto(placeholders, owner, null, values));
            suffix.set("<red>");
            assertTrue(text.sampleInto(placeholders, owner, null, values));
            assertEquals("Alex<red>", SafeMiniMessage.plainText(text.renderFromValues(values)));
        }
    }
}
