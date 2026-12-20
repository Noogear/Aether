package com.aether.host;

import com.aether.core.arch.BytecodeArchGuard;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherHostTest {

    @Test
    void hostLoadsManagedLibraryCoordinatesAndHasZeroNmsDependencies() {
        List<String> coords = AetherLibLoader.loadCoordinates();
        assertTrue(coords.stream().anyMatch(c -> c.startsWith("com.zaxxer:HikariCP:")));
        assertTrue(coords.stream().anyMatch(c -> c.startsWith("com.github.ben-manes.caffeine:caffeine:")));
        assertTrue(coords.stream().anyMatch(c -> c.startsWith("org.xerial:sqlite-jdbc:")));

        BytecodeArchGuard guard = BytecodeArchGuard.scanMainClassesOf(AetherLibPlugin.class);
        guard.assertNoDependencyOn(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "com.github.retrooper.packetevents.",
                "net.momirealms.sparrow."
        ));
    }
}
