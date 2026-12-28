package com.aether.sky.addon.skyblock;

import com.aether.core.config.YamlLoader;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.api.GameModeProfile.Spawn;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class BlueprintSettingsTest {
    @Test void defaultWandUsesTheSharedItemCodec() {
        var raw = YamlLoader.loadStream(getClass().getResourceAsStream("/config.yml"));
        var settings = BlueprintSettings.CODEC.decodeOrThrow(raw.section("blueprint.placement"));
        assertEquals(new Spawn(0, 3, 0, 0, 0), settings.spawn());
        assertEquals(Material.BLAZE_ROD, settings.wand().material());
        assertFalse(settings.wand().rawComponents().isEmpty());
        assertTrue(settings.glassWalls());
        assertFalse(settings.clipStructuresToIslandBounds());
        assertFalse(settings.detectBedrockAnchor());
        assertTrue(settings.postPasteCommands().isEmpty());
    }

    @Test void customPlacementAndMultilineWelcomesDecode() {
        var settings = BlueprintSettings.CODEC.decodeOrThrow(YamlLoader.parseString("""
                spawn: {offset-x: 1, offset-y: -2.5, offset-z: 4, yaw: 90, pitch: -30}
                detect-bedrock-anchor: true
                clip-structures-to-island-bounds: true
                post-paste-commands: ["say <owner>", "[PLAYER] home"]
                glass-walls: false
                wand: {material: STICK, name: "Wand"}
                """));
        assertEquals(new Spawn(1, -2.5, 4, 90, -30), settings.spawn());
        assertEquals(Material.STICK, settings.wand().material());
        assertEquals(2, settings.postPasteCommands().size());
        assertTrue(settings.clipStructuresToIslandBounds());
        assertTrue(settings.detectBedrockAnchor());
        assertFalse(settings.glassWalls());
        var display = WelcomeDisplays.Settings.compile(true, 3.5, List.of("Welcome", "<owner>"));
        assertEquals(3.5, display.offset());
        var rendered = display.lines().render(Placeholder.unparsed("owner", "<gold>Alex"));
        assertEquals("Welcome\n<gold>Alex", PlainTextComponentSerializer.plainText().serialize(rendered));
        assertNull(WelcomeDisplays.Settings.compile(false, 0, List.of()).lines());
    }

    @Test void templateReadsCoalesceAndInFlightGenerationsCannotOverwriteClearCache() {
        var queue = new ArrayDeque<Runnable>();
        var loads = new KeyedCoalescer.Loads<Starter.Slot, ChunkTemplate>(queue::addLast);
        var starter = new Starter(List.of());
        var a = ChunkTemplate.builder(1, 1, 1, 0, 0, 0).build();
        var b = ChunkTemplate.builder(2, 1, 1, 0, 0, 0).build();
        var old = starter.slot(World.Environment.NORMAL);
        var first = old.read(loads, () -> a);
        var second = old.read(loads, () -> fail("Duplicate read"));
        assertEquals(1, queue.size());
        first.cancel(false);
        assertEquals(1, starter.clearCache());
        var fresh = starter.slot(World.Environment.NORMAL);
        var next = fresh.read(loads, () -> b);
        queue.removeLast().run();
        assertSame(b, next.join());
        queue.removeFirst().run();
        assertSame(a, second.join());
        assertSame(b, starter.slot(World.Environment.NORMAL).read(loads, () -> fail("Lost cache")).join());
        assertTrue(queue.isEmpty());
    }

    @Test void staleRefreshAndOwnerLookupCannotRetireAReplacementScene() {
        var id = UUID.randomUUID();
        var settings = WelcomeDisplays.Settings.compile(true, 2, List.of("<owner>"));
        var old = new WelcomeDisplays.Generation(settings);
        var first = old.reserve(id);
        assertNotNull(first);
        assertNull(old.reserve(id));
        old.close();
        assertTrue(first.isClosed());
        var active = new WelcomeDisplays.Generation(settings);
        var second = active.reserve(id);
        assertNotNull(second);
        old.retain(Set.of());
        old.discard(id, first);
        assertNull(old.reserve(id));
        assertFalse(second.isClosed());
        active.hide(id);
        var fresh = active.reserve(id);
        assertTrue(second.isClosed());
        active.discard(id, second);
        active.retain(Set.of(id));
        assertFalse(fresh.isClosed());
        active.close();
        assertTrue(fresh.isClosed());
        var disabled = new WelcomeDisplays.Generation(WelcomeDisplays.Settings.compile(false, 0, List.of()));
        assertNull(disabled.reserve(id));
    }
}
