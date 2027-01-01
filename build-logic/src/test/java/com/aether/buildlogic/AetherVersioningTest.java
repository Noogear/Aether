package com.aether.buildlogic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherVersioningTest {

    @Test
    void calVerParsesFormatsComparesAndAdvancesCorrectly() {
        CalVer dec1 = CalVer.parse("26.12.1").orElseThrow();
        CalVer dec2 = CalVer.parse("26.12.2").orElseThrow();
        CalVer dec10 = CalVer.parse("26.12.10").orElseThrow();
        CalVer apr1 = CalVer.parse("26.4.1").orElseThrow();
        CalVer jan1 = CalVer.parse("27.1.1").orElseThrow();

        assertEquals("26.12.1", dec1.toString());
        assertEquals("26.4.1", apr1.toString());
        assertEquals("economy/26.12.1", dec1.toTag("economy"));
        assertTrue(CalVer.parseTag("economy", "economy/26.12.10").isPresent());
        assertTrue(CalVer.parseTag("economy", "aether-lib/26.12.10").isEmpty());

        // Reject padded month, 4-digit year, zero release, out-of-range month
        assertTrue(CalVer.parse("26.04.1").isEmpty());
        assertTrue(CalVer.parse("2026.12.1").isEmpty());
        assertTrue(CalVer.parse("26.12.0").isEmpty());
        assertTrue(CalVer.parse("26.13.1").isEmpty());
        assertTrue(CalVer.parse("3.0.0-SNAPSHOT").isEmpty());

        // Numeric ordering (not lexicographic)
        assertTrue(apr1.compareTo(dec1) < 0);
        assertTrue(dec2.compareTo(dec10) < 0);
        assertTrue(dec10.compareTo(jan1) < 0);

        // Same-month increment, cross-month reset, cross-year reset, clock-skew monotonicity
        assertEquals(dec2, dec1.nextFor(YearMonth.of(2026, 12)));
        assertEquals(jan1, dec10.nextFor(YearMonth.of(2027, 1)));
        assertEquals(new CalVer(27, 4, 1), dec10.nextFor(YearMonth.of(2027, 4)));
        assertEquals(new CalVer(26, 12, 11), dec10.nextFor(YearMonth.of(2026, 11)));
    }

    @Test
    void releaseUnitGroupsModulesByDeliverableBoundary() {
        assertEquals(ReleaseUnit.AETHER_LIB, ReleaseUnit.forProjectPath(":"));
        assertEquals(ReleaseUnit.AETHER_LIB, ReleaseUnit.forProjectPath(":lib:aether-core"));
        assertEquals(ReleaseUnit.AETHER_LIB, ReleaseUnit.forProjectPath(":lib:aether-engine"));
        assertEquals(ReleaseUnit.AETHER_LIB, ReleaseUnit.forProjectPath(":lib:aether-gameplay"));
        assertEquals(ReleaseUnit.AETHER_LIB, ReleaseUnit.forProjectPath(":lib:aether-compat"));
        assertEquals(ReleaseUnit.AETHER_LIB, ReleaseUnit.forProjectPath(":lib:aether-host"));
        assertEquals(ReleaseUnit.AETHER_LIB, ReleaseUnit.forProjectPath(":lib:aether-bom"));

        ReleaseUnit economyApp = ReleaseUnit.forProjectPath(":plugins:economy:app");
        ReleaseUnit economyApi = ReleaseUnit.forProjectPath(":plugins:economy:api");
        assertEquals("economy", economyApp.id());
        assertEquals(List.of("plugins/economy"), economyApp.scopePaths());
        assertEquals(economyApp, economyApi);

        ReleaseUnit shop = ReleaseUnit.forProjectPath(":plugins:shop:app");
        assertEquals("shop", shop.id());
        assertEquals("com.aether", ReleaseUnit.AETHER_LIB.moduleGroup("com.aether"));
        assertEquals("com.aether.shop", ReleaseUnit.forProjectPath(":plugins:shop:api").moduleGroup("com.aether"));
        assertEquals("com.aether.sky", ReleaseUnit.forProjectPath(":plugins:sky:api").moduleGroup("com.aether"));
        assertEquals(List.of("plugins/shop"), shop.scopePaths());
    }

    @Test
    void resolverHandlesOverridesFallbackDirtyAndClockCrossMonth() {
        ReleaseUnit economy = ReleaseUnit.forProjectPath(":plugins:economy:app");
        FakeGitClient git = new FakeGitClient();
        git.isRepo = false;

        // Non-Git fallback
        AetherVersionResolver fallbackResolver = new AetherVersionResolver(
                git, YearMonth.of(2026, 12), "26.12.1-dev.0", null, Map.of()
        );
        var fb = fallbackResolver.resolve(economy);
        assertEquals("26.12.1-dev.0", fb.version());
        assertEquals("fallback", fb.source());

        // Unit override wins over global override
        AetherVersionResolver overrideResolver = new AetherVersionResolver(
                git, YearMonth.of(2026, 12), "26.12.1-dev.0", "26.12.9", Map.of("economy", "26.12.5")
        );
        assertEquals("26.12.5", overrideResolver.resolve(economy).version());
        assertEquals("26.12.9", overrideResolver.resolve(ReleaseUnit.AETHER_LIB).version());

        // Released unit remains frozen even after calendar rolls into next month
        git.isRepo = true;
        git.hasHead = true;
        git.mergedTags = List.of("economy/26.12.3");
        git.allTags = List.of("economy/26.12.3");
        git.commitsAhead = 0;
        git.dirty = false;
        git.lastCommitYm = YearMonth.of(2026, 12);

        AetherVersionResolver nextMonthResolver = new AetherVersionResolver(
                git, YearMonth.of(2027, 1), null, null, Map.of()
        );
        var frozen = nextMonthResolver.resolve(economy);
        assertEquals("26.12.3", frozen.version());
        assertTrue(frozen.released());
        assertTrue(nextMonthResolver.planRelease(economy, false).skipped());

        // Forced release uses next month reset (.1)
        var forced = nextMonthResolver.planRelease(economy, true);
        assertFalse(forced.skipped());
        assertEquals("economy/27.1.1", forced.tagName());

        // Unmerged higher tag on another branch prevents tag collision
        git.allTags = List.of("economy/26.12.3", "economy/27.1.1");
        git.commitsAhead = 2;
        var collisionSafe = nextMonthResolver.planRelease(economy, false);
        assertEquals("economy/27.1.2", collisionSafe.tagName());

        // Dirty tree rejects tagging
        git.dirty = true;
        assertThrows(IllegalStateException.class, () -> nextMonthResolver.planRelease(economy, false));
    }

    @Test
    void endToEndGitRepositorySupportsIndependentDeliverableTaggingAndCommitCounts(@TempDir Path repoDir)
            throws Exception {
        runGit(repoDir, Map.of(), "init");
        runGit(repoDir, Map.of(), "config", "user.name", "Aether Bot");
        runGit(repoDir, Map.of(), "config", "user.email", "bot@aether.local");

        Map<String, String> dec2026 = Map.of(
                "GIT_AUTHOR_DATE", "2026-12-22T12:00:00+08:00",
                "GIT_COMMITTER_DATE", "2026-12-22T12:00:00+08:00"
        );
        Map<String, String> jan2027 = Map.of(
                "GIT_AUTHOR_DATE", "2027-01-10T10:00:00+08:00",
                "GIT_COMMITTER_DATE", "2027-01-10T10:00:00+08:00"
        );

        ReleaseUnit libUnit = ReleaseUnit.AETHER_LIB;
        ReleaseUnit ecoUnit = ReleaseUnit.forProjectPath(":plugins:economy:app");
        GitRepoClient git = new GitRepoClient.ProcessGitRepoClient(repoDir.toFile());

        // 2 commits in lib, 1 commit in economy -> independent initial dev counts
        writeAndCommit(repoDir, "lib/aether-core/A.txt", "v1", "lib commit 1", dec2026);
        writeAndCommit(repoDir, "lib/aether-engine/B.txt", "v1", "lib commit 2", dec2026);
        writeAndCommit(repoDir, "plugins/economy/app/E.txt", "v1", "eco commit 1", dec2026);

        AetherVersionResolver decResolver = new AetherVersionResolver(
                git, YearMonth.of(2026, 12), null, null, Map.of()
        );
        assertEquals("26.12.1-dev.2", decResolver.resolve(libUnit).version());
        assertEquals("26.12.1-dev.1", decResolver.resolve(ecoUnit).version());

        // Tag only aether-lib -> aether-lib becomes released 26.12.1, economy remains dev
        var libRelease1 = decResolver.executeRelease(libUnit, false, false);
        assertEquals("aether-lib/26.12.1", libRelease1.tagName());
        assertEquals("26.12.1", decResolver.resolve(libUnit).version());
        assertTrue(decResolver.resolve(libUnit).released());
        assertEquals("26.12.1-dev.1", decResolver.resolve(ecoUnit).version());

        // Tag economy -> economy becomes released 26.12.1
        var ecoRelease1 = decResolver.executeRelease(ecoUnit, false, false);
        assertEquals("economy/26.12.1", ecoRelease1.tagName());
        assertEquals("26.12.1", decResolver.resolve(ecoUnit).version());

        // 3 commits in lib only -> lib increments to 26.12.2-dev.3; economy stays frozen at 26.12.1
        writeAndCommit(repoDir, "lib/aether-core/A.txt", "v2", "lib commit 3", dec2026);
        writeAndCommit(repoDir, "lib/aether-gameplay/G.txt", "v1", "lib commit 4", dec2026);
        writeAndCommit(repoDir, "lib/aether-host/H.txt", "v1", "lib commit 5", dec2026);

        assertEquals("26.12.2-dev.3", decResolver.resolve(libUnit).version());
        assertEquals("26.12.1", decResolver.resolve(ecoUnit).version());
        assertTrue(decResolver.resolve(ecoUnit).released());

        // Uncommitted edit in economy marks ONLY economy dirty and blocks release
        Path ecoFile = repoDir.resolve("plugins/economy/app/E.txt");
        Files.writeString(ecoFile, "dirty-edit", StandardCharsets.UTF_8);
        assertEquals("26.12.2-dev.0.dirty", decResolver.resolve(ecoUnit).version());
        assertEquals("26.12.2-dev.3", decResolver.resolve(libUnit).version());
        assertThrows(IllegalStateException.class, () -> decResolver.planRelease(ecoUnit, false));

        // Revert dirty edit -> economy returns to clean 26.12.1
        Files.writeString(ecoFile, "v1", StandardCharsets.UTF_8);
        assertEquals("26.12.1", decResolver.resolve(ecoUnit).version());

        // Cross into Jan 2027: 2 commits in economy -> 27.1.1-dev.2, then tag -> 27.1.1
        writeAndCommit(repoDir, "plugins/economy/app/E.txt", "v2", "eco jan 1", jan2027);
        writeAndCommit(repoDir, "plugins/economy/app/E.txt", "v3", "eco jan 2", jan2027);

        AetherVersionResolver janResolver = new AetherVersionResolver(
                git, YearMonth.of(2027, 1), null, null, Map.of()
        );
        assertEquals("27.1.1-dev.2", janResolver.resolve(ecoUnit).version());
        assertEquals("26.12.2-dev.3", janResolver.resolve(libUnit).version());

        var ecoJanRelease = janResolver.executeRelease(ecoUnit, false, false);
        assertEquals("economy/27.1.1", ecoJanRelease.tagName());
        assertEquals("27.1.1", janResolver.resolve(ecoUnit).version());
        assertTrue(janResolver.resolve(ecoUnit).released());
    }

    private static void writeAndCommit(
            Path repoDir,
            String relativePath,
            String content,
            String message,
            Map<String, String> env
    ) throws Exception {
        Path file = repoDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        runGit(repoDir, env, "add", relativePath);
        runGit(repoDir, env, "commit", "-m", message);
    }

    private static void runGit(Path repoDir, Map<String, String> env, String... args)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repoDir.toAbsolutePath().toString());
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.environment().putAll(env);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = proc.waitFor();
        if (code != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed (" + code + "): " + output);
        }
    }

    private static final class FakeGitClient implements GitRepoClient {
        boolean isRepo = true;
        boolean hasHead = true;
        List<String> mergedTags = List.of();
        List<String> allTags = List.of();
        int commitsAhead;
        YearMonth lastCommitYm;
        boolean dirty;
        final List<String> createdTags = new ArrayList<>();

        @Override
        public boolean isGitRepo() {
            return isRepo;
        }

        @Override
        public boolean hasHead() {
            return hasHead;
        }

        @Override
        public List<String> listMergedTags(String tagPrefix) {
            return mergedTags;
        }

        @Override
        public List<String> listAllTags(String tagPrefix) {
            return allTags;
        }

        @Override
        public int countCommits(String fromTagOrNull, List<String> scopePaths) {
            return commitsAhead;
        }

        @Override
        public Optional<YearMonth> latestCommitYearMonth(List<String> scopePaths) {
            return Optional.ofNullable(lastCommitYm);
        }

        @Override
        public boolean isDirty(List<String> scopePaths) {
            return dirty;
        }

        @Override
        public void createAnnotatedTag(String tagName, String message) {
            createdTags.add(tagName);
        }
    }
}
