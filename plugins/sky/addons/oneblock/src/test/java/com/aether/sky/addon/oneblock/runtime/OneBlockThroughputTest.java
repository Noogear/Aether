package com.aether.sky.addon.oneblock.runtime;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.pack.OneBlockPackLoader;
import com.aether.sky.addon.oneblock.storage.OneBlockLiveProgress;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;

import java.lang.management.ManagementFactory;
import java.util.UUID;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Development probe for the actual career counter + routing path; excludes the server, packets and inventory. */
final class OneBlockThroughputTest {
    @Test
    void oneMillionPhysicalBreaksAcrossActiveIslands(TestReporter report) {
        var population = new OneBlockLiveProgress[1024];
        for (int i = 0; i < population.length; i++) {
            var j = new OneBlockGame(new UUID(10, i), new UUID(20, i), OneBlockExamples.FULL, new OneBlockGame.Account());
            j.set(RANK, 10);
            j.resetCycle();
            j.write(j.rules.symbols.slot("upgrade.gear__sets"), 4);
            j.write(j.rules.symbols.slot("upgrade.core__core_altar"), 20);
            j.write(j.rules.symbols.slot("upgrade.talent__talent"), 14);
            j.set(COINS, 1000000);
            j.write(j.rules.symbols.slot("state.overclock__overclock.normal"), 1);
            j.write(j.rules.symbols.slot("state.overclock__overclock.budget"), 1000000);
            population[i] = new OneBlockRun(j).anchor((i & 1) == 0 ? Role.OVERWORLD : Role.NETHER);
        }
        ThreadMXBean bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        drive(population, 400);
        long startBytes = bean.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        drive(population, 1024);
        long elapsed = System.nanoTime() - start;
        long bytes = bean.getCurrentThreadAllocatedBytes() - startBytes;
        int breaks = 1024 * population.length;
        report.publishEntry("OneBlockProbe", breaks + " breaks, " + elapsed / (double) breaks + " ns/op, "
                + bytes / (double) breaks + " B/op");
        for (var anchor : population) {
            assertEquals(1424, anchor.minedCount());
            assertEquals(1424, anchor.run.game.get(LIFETIME));
            assertTrue(anchor.run.game.get(PROGRESS) > 1424);
            assertTrue(anchor.run.game.get(SPENT) > 0);
        }
        if (startBytes >= 0) assertTrue(bytes < breaks, "Unexpected per-break allocation: " + bytes);
    }

    @Test
    void compiledMeterAndLinksKeepScratchStorageAcrossOneMillionBreaks(TestReporter report) {
        var loader = new OneBlockPackLoader(java.nio.file.Path.of("src/test/resources/tide"),
                key -> { throw new AssertionError(key); }, null, () -> "harbor:tide", () -> {});
        var live = new OneBlockLiveProgress[128];
        for (int i = 0; i < live.length; i++) {
            var game = new OneBlockGame(new UUID(7, i), new UUID(8, i), loader.get(), new OneBlockGame.Account());
            live[i] = new OneBlockRun(game).anchor(Role.OVERWORLD);
        }
        drive(live, 2048);
        ThreadMXBean bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        long startBytes = bean.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        drive(live, 8192);
        long elapsed = System.nanoTime() - start;
        long bytes = bean.getCurrentThreadAllocatedBytes() - startBytes;
        int breaks = live.length * 8192;
        report.publishEntry("TideProbe", breaks + " breaks, " + elapsed / (double) breaks + " ns/op, "
                + bytes / (double) breaks + " B/op");
        if (startBytes >= 0) assertTrue(bytes < breaks, "Unexpected per-break allocation: " + bytes);
        for (var anchor : live) assertEquals(5120, anchor.run.game.value("asset.harbor__0_pearl"));
    }

    private static void drive(OneBlockLiveProgress[] population, int rounds) {
        for (int n = 0; n < rounds; n++) {
            for (var anchor : population) anchor.advanceStage();
        }
    }
}
