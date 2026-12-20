package com.aether.core;

import com.aether.core.arch.BytecodeArchGuard;
import com.aether.core.kernel.ComponentContainer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** L3 Java 25 Class-File bytecode guard ensuring {@code lib:aether-core} stays pure Java 25 (0 Bukkit / 0 NMS). */
final class AetherCoreArchTest {

    private static final BytecodeArchGuard GUARD = BytecodeArchGuard.scanMainClassesOf(ComponentContainer.class);

    @Test
    void coreHasNoPackageCycles() {
        assertTrue(GUARD.classCount() >= 10);
        GUARD.assertNoPackageCycles("com.aether.core");
    }

    @Test
    void coreNeverDependsOnMinecraftPaperOrLegacyWrappers() {
        GUARD.assertNoDependencyOn(List.of(
                "org.bukkit.",
                "io.papermc.",
                "net.minecraft.",
                "ca.spottedleaf.moonrise.",
                "com.github.retrooper.packetevents.",
                "io.github.retrooper.packetevents.",
                "net.momirealms.sparrow."
        ));
    }
}
