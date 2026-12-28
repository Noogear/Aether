package com.aether.sky.app.blueprint;

import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.blueprint.BlueprintGeometry.Limit;
import com.aether.sky.app.blueprint.BlueprintGeometry.Point;
import com.aether.sky.app.blueprint.SchematicCommand.Action;
import org.bukkit.block.structure.StructureRotation;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class BlueprintPlacementTest {
    private static final Island.Area AREA = new Island.Area(0, 0, 32, 1, 8, 80);
    private static final Point CENTER = new Point(AREA.anchorX(), AREA.baseY(), AREA.anchorZ());
    private static final Limit BOUNDS = new Limit(AREA, -64, 319, false);

    @Test void bedrockAndExplicitOriginsDoNotChangeSourceTemplate() {
        var template = ChunkTemplate.builder(4, 4, 5, 1, 1, 1).set(3, 2, 0, "minecraft:bedrock").build();
        var explicit = BlueprintGeometry.fit(template, CENTER, BOUNDS, false);
        assertEquals(new RegionBox(7, 79, 7, 10, 82, 11), explicit.window());
        var detected = BlueprintGeometry.fit(template, CENTER, BOUNDS, true);
        assertEquals(new RegionBox(5, 78, 8, 8, 81, 12), detected.window());
        assertEquals(43, detected.index(CENTER.x(), CENTER.y(), CENTER.z()));
        assertEquals(1, template.originX());
    }

    @Test void clippingRejectsEmptyWindowsAndOnlyRetainsLocalEntities() {
        var wide = ChunkTemplate.builder(20, 12, 4, 10, 1, 2).build();
        var point = new Point(8, 319, 8);
        assertThrows(SkyProblem.class, () -> BlueprintGeometry.fit(wide, point, BOUNDS, false));
        var clipped = new Limit(AREA, -64, 319, true);
        var plan = BlueprintGeometry.fit(wide, point, clipped, false);
        assertEquals(new RegionBox(0, 318, 6, 15, 319, 9), plan.window());
        assertTrue(plan.contains(15.9, 319.9, 9.9));
        assertFalse(plan.contains(16, 319, 9));
        assertFalse(plan.contains(15, 320, 9));
        assertEquals(2, plan.index(0, 318, 6));
        assertThrows(SkyProblem.class, () -> BlueprintGeometry.fit(wide, new Point(-64, 66, 8), clipped, false));
        assertThrows(SkyProblem.class, () -> BlueprintGeometry.checkSize(1048576, 1, 1));
        assertThrows(SkyProblem.class, () -> BlueprintGeometry.checkSize(128, 65, 128));
    }

    @Test void cellIndexIsLocalToEachChunkAtNegativeCoordinates() {
        assertEquals(0, BlueprintLayers.cell(-16, -64, 16, -64));
        assertEquals(15, BlueprintLayers.cell(-1, -61, 31, -64));
        assertEquals(16, BlueprintLayers.cell(0, -60, 0, -64));
        assertEquals(1535, BlueprintLayers.cell(15, 319, -1, -64));
        assertEquals(-1, BlueprintLayers.sample(-1, -1, 2));
        assertEquals(1, BlueprintLayers.sample(0, -1, 1));
        assertEquals(2, BlueprintLayers.sample(0, -1, 3));
    }

    @Test void signAndCommandTokensAreLiteralAndPlayerPrefixesDoNotEscalate() {
        var tokens = new BlueprintTokens("Alex", "Sam", "0123");
        var spot = new IslandSpot("sky:test", -0.5, 83.4, 10.5, 0, 0);
        assertEquals("Alex Sam 0123", tokens.sign("<owner> <player> <island_id>"));
        var line = tokens.command("/say <player> <world> <x> <y> <z>", spot);
        assertEquals("say Sam sky:test -1 83 10", line.line());
        assertFalse(line.asPlayer());
        assertTrue(tokens.command("[PLAYER] /help", spot).asPlayer());
        assertEquals(new BlueprintTokens.Command(true, "home"), tokens.command(" [sudo] home", spot));
        assertThrows(IllegalArgumentException.class, () -> tokens.command("[PLAYER]", spot));
    }

    @Test void commandArgumentsHaveExplicitDefaultsAndInvalidRotationsFail() {
        var paste = SchematicCommand.parse("schem paste tower");
        assertEquals(BlueprintPlacement.Options.INITIAL, paste.options());
        var rotated = SchematicCommand.parse("schem paste tower 270 false false true").options();
        assertEquals(StructureRotation.COUNTERCLOCKWISE_90, rotated.rotation());
        assertFalse(rotated.ignoreAir());
        assertFalse(rotated.entities());
        assertTrue(rotated.biomes());
        assertTrue(SchematicCommand.parse("SCHEM SAVE house true").flag(3, false));
        assertFalse(SchematicCommand.parse("schem save house").flag(3, false));
        assertThrows(SkyProblem.class, () -> SchematicCommand.parse("schem rename a"));
        assertThrows(SkyProblem.class, () -> SchematicCommand.parse("schem delete a b"));
        assertThrows(SkyProblem.class, () -> SchematicCommand.parse("schem paste a 45").options());
        assertThrows(SkyProblem.class, () -> SchematicCommand.parse("schem paste a 90 typo").options());
    }

    @Test void selectionIsNormalizedAndAnotherWorldClearsStaleOrigin() {
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var state = new BlueprintSelection();
        state.mark(first, Action.POS1, new Point(7, 64, 8));
        state.mark(first, Action.POS2, new Point(-3, 63, 1));
        var box = state.box(first);
        assertEquals(new RegionBox(-3, 63, 1, 7, 64, 8), box);
        assertEquals(new Point(2, 63, 5), state.origin(box));
        state.mark(first, Action.ORIGIN, CENTER);
        assertEquals(CENTER, state.origin(box));
        assertEquals(12, BlueprintSelection.edges(box).stream().distinct().count());
        var large = new RegionBox(0, 0, 0, 8192, 100, 2);
        assertTrue(BlueprintSelection.edges(large).stream().allMatch(e -> e.steps() >= 2 && e.steps() <= 16));
        state.mark(second, Action.POS2, CENTER);
        assertNull(state.box(first));
        assertNull(state.box(second));
        state.mark(second, Action.POS1, new Point(0, 0, 0));
        assertEquals(new Point(4, 0, 4), state.origin(state.box(second)));
    }

    @Test void boundsIncludeMisalignedChunksAndRotatedActorsStayInsideWorldSpace() {
        BlueprintGeometry.checkWindow(new RegionBox(0, -64, 0, 65535, 319, 0), -64, 319);
        assertThrows(SkyProblem.class, () ->
                BlueprintGeometry.checkWindow(new RegionBox(1, -64, 0, 65536, 319, 0), -64, 319));
        assertThrows(SkyProblem.class, () ->
                BlueprintGeometry.checkWindow(new RegionBox(0, -65, 0, 1, 1, 1), -64, 319));
        double edge = BlueprintLayers.translate(25_000_000, Math.nextDown(8.0), 8);
        assertEquals(25_000_007, (int) Math.floor(edge));
        assertEquals(-5.75, BlueprintLayers.translate(-6, 0.25, 8));
        assertTrue(BlueprintTokens.requiresName("give <player> stone"));
        assertTrue(BlueprintTokens.requiresName("say <owner>"));
        assertFalse(BlueprintTokens.requiresName("say <island_id>"));
    }

    @Test void consoleSuggestionsOnlyOfferFileOperations() {
        var console = SchematicCommand.suggestions(false);
        assertTrue(console.containsAll(java.util.List.of("schem list", "schem delete", "schem rename",
                "schem export", "schem import", "schem clearcache")));
        assertEquals(6, console.size());
        assertTrue(SchematicCommand.suggestions(true).containsAll(console));
    }
}
