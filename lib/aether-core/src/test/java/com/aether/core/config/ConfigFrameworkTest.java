package com.aether.core.config;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ReloadReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConfigFrameworkTest {

    enum QuestType {
        MINE,
        KILL,
        CRAFT
    }

    @Test
    void interpolatorResolvesEnvDefaultsNestedFallbacksEscapesAndReportsMissingSpans() {
        Map<String, String> env = Map.of(
                "DB_HOST", "db.prod.local",
                "DB_PORT", "5433",
                "FALLBACK_USER", "aether_svc"
        );
        ConfigInterpolator interp = ConfigInterpolator.of(env::get);
        ConfigDiagnostics diag = new ConfigDiagnostics();

        String yaml = """
                database:
                  host: "${DB_HOST}"
                  port: "${DB_PORT:5432}"
                  user: "${PRIMARY_USER:${FALLBACK_USER:root}}"
                  empty-default: "${UNSET_EMPTY:}"
                  literal: "$${NOT_AN_ENV}"
                  missing: "${REQUIRED_SECRET}"
                tags:
                  - "host=${DB_HOST}"
                  - "$${KEEP_ME}"
                """;

        YamlSection root = YamlLoader.parseString("config.yml", yaml, new YamlLoadOptions(interp, true), diag);
        YamlSection db = root.section("database");

        assertEquals("db.prod.local", db.string("host", ""));
        assertEquals(5433, db.intValue("port", 0));
        assertEquals("aether_svc", db.string("user", ""));
        assertEquals("", db.string("empty-default", "x"));
        assertEquals("${NOT_AN_ENV}", db.string("literal", ""));
        assertEquals(List.of("host=db.prod.local", "${KEEP_ME}"), root.stringList("tags"));

        assertTrue(diag.hasErrors());
        assertEquals(1, diag.errorCount());
        ConfigDiagnostics.Entry err = diag.errors().getFirst();
        assertEquals("database.missing", err.path());
        assertNotNull(err.span());
        assertEquals("config.yml", err.span().source());
        assertEquals(7, err.span().line());
        assertTrue(err.message().contains("REQUIRED_SECRET"));

        // Verify ConfigDiagnostics catches malformed numeric strings & floats for int/long/double
        YamlSection badNums = YamlLoader.parseString("bad.yml", "port: abc\nfrac: 1.5\nrate: nope\n", YamlLoadOptions.DEFAULT, null);
        ConfigDiagnostics numDiag = new ConfigDiagnostics();
        assertEquals(80, numDiag.requireIntInRange(badNums, "port", 1, 65535, 80));
        assertEquals(10L, numDiag.requireLongInRange(badNums, "frac", 1L, 100L, 10L));
        assertEquals(1.0D, numDiag.requireDoubleInRange(badNums, "rate", 0.0D, 10.0D, 1.0D));
        assertEquals(3, numDiag.errorCount());
    }

    @Test
    void yamlSyncMergesMissingKeysNonDestructivelyPreservingCommentsPlaceholdersAndRotatingBackups(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.yml");
        String userYaml = """
                # User custom header comment
                database:
                  # Keep my prod host and env secret!
                  host: "prod.db.internal"
                  password: "${DB_PASSWORD}"
                custom-user-flag: true
                """;
        String defaultV2 = """
                # Default header
                database:
                  host: "127.0.0.1"
                  password: ""
                  # Added in v2: connection pool size
                  pool-size: 8
                # Added in v2: confirm threshold
                pay-confirm-threshold: 100000
                """;
        Files.writeString(file, userYaml, StandardCharsets.UTF_8);

        YamlSync.SyncResult first = YamlSync.syncFile(file, utf8(defaultV2), YamlSync.SyncMode.MERGE_MISSING, 2);
        assertTrue(first.modified());
        assertFalse(first.created());
        assertEquals(List.of("database.pool-size", "pay-confirm-threshold"), first.addedPaths());
        assertNotNull(first.backupFile());
        assertTrue(Files.exists(first.backupFile()));

        String merged = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(merged.contains("# User custom header comment"));
        assertTrue(merged.contains("# Keep my prod host and env secret!"));
        assertTrue(merged.contains("prod.db.internal"));
        assertTrue(merged.contains("${DB_PASSWORD}"));
        assertTrue(merged.contains("custom-user-flag: true"));
        assertTrue(merged.contains("# Added in v2: connection pool size"));
        assertTrue(merged.contains("pool-size: 8"));
        assertTrue(merged.contains("pay-confirm-threshold: 100000"));

        // Second sync with identical schema is a 0-touch no-op
        YamlSync.SyncResult second = YamlSync.syncFile(file, utf8(defaultV2), YamlSync.SyncMode.MERGE_MISSING, 2);
        assertFalse(second.modified());
        assertNull(second.backupFile());

        // Trigger 2 more merges to verify backup rotation caps at maxBackups=2
        Thread.sleep(15);
        YamlSync.syncFile(file, utf8(defaultV2 + "extra-v3: 1\n"), YamlSync.SyncMode.MERGE_MISSING, 2);
        Thread.sleep(15);
        YamlSync.syncFile(file, utf8(defaultV2 + "extra-v3: 1\nextra-v4: 2\n"), YamlSync.SyncMode.MERGE_MISSING, 2);
        try (Stream<Path> backups = Files.list(dir.resolve(".backups"))) {
            assertEquals(2L, backups.count());
        }

        // Malformed user YAML must never be clobbered during MERGE_MISSING
        Path broken = dir.resolve("broken.yml");
        String malformed = "key: [unclosed\n";
        Files.writeString(broken, malformed, StandardCharsets.UTF_8);
        YamlSync.SyncResult brokenRes = YamlSync.syncFile(broken, utf8(defaultV2), YamlSync.SyncMode.MERGE_MISSING, 2);
        assertFalse(brokenRes.modified());
        assertEquals(malformed, Files.readString(broken, StandardCharsets.UTF_8));
    }

    @Test
    void diagnosticsCollectsMultipleErrorsSpansListIndicesAndSpellingSuggestions() {
        String yaml = """
                title: "   "
                reward-coims: 500
                objectives:
                  - type: MINE
                    amount: 64
                  - type: KIL
                    amount: -5
                """;
        YamlSection root = YamlLoader.parseString("quests/daily.yml", yaml, YamlLoadOptions.DEFAULT, null);
        ConfigDiagnostics diag = new ConfigDiagnostics();

        diag.requireString(root, "title");
        diag.warnUnknownKeys(root, Set.of("title", "reward-coins", "objectives"));
        List<YamlSection> objs = root.sectionList("objectives");
        assertEquals(2, objs.size());
        assertEquals(QuestType.MINE, diag.requireEnum(objs.get(0), "type", QuestType.class, QuestType.MINE));
        assertEquals(64, diag.requireIntInRange(objs.get(0), "amount", 1, 1000, 1));
        diag.requireEnum(objs.get(1), "type", QuestType.class, QuestType.MINE);
        diag.requireIntInRange(objs.get(1), "amount", 1, 1000, 1);

        assertEquals(3, diag.errorCount());
        assertEquals(1, diag.warningCount());

        String report = diag.formatReport();
        assertTrue(report.contains("quests/daily.yml:1:1 (title)"));
        assertTrue(report.contains("quests/daily.yml:2:1 (reward-coims): Unknown key 'reward-coims'. Did you mean 'reward-coins'?"));
        assertTrue(report.contains("quests/daily.yml:6:5 (objectives[1].type): Unknown value 'KIL'"));
        assertTrue(report.contains("Did you mean 'KILL'?"));
        assertTrue(report.contains("quests/daily.yml:7:5 (objectives[1].amount): Expected integer in [1, 1000], got -5"));

        ConfigDiagnostics.ValidationException ex =
                assertThrows(ConfigDiagnostics.ValidationException.class, () -> diag.throwIfErrors("daily-quest"));
        assertEquals(4, ex.entries().size());
    }

    @Test
    void configHandleIntegratesMergeSyncInterpolationAndDiagnosticWarnings(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("service.yml");
        Files.writeString(cfg, """
                host: "${SVC_HOST:localhost}"
                typo-key: 1
                """, StandardCharsets.UTF_8);

        List<ConfigDiagnostics> reportedDiags = new ArrayList<>();
        List<YamlSync.SyncResult> syncEvents = new ArrayList<>();

        ConfigHandle<String> handle = ConfigHandle.<String>builder("svc-cfg", cfg, (sec, diag) -> {
                    diag.warnUnknownKeys(sec, Set.of("host", "port"));
                    int port = diag.requireIntInRange(sec, "port", 1, 65535, 8080);
                    return sec.string("host", "") + ":" + port;
                })
                .defaultResource(utf8("host: 127.0.0.1\nport: 9090\n"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .interpolator(ConfigInterpolator.of(Map.of("SVC_HOST", "api.aether.gg")::get))
                .onSync(syncEvents::add)
                .onDiagnostics(reportedDiags::add)
                .build();

        assertEquals("api.aether.gg:9090", handle.get());
        assertEquals(1, syncEvents.size());
        assertEquals(List.of("port"), syncEvents.getFirst().addedPaths());
        assertEquals(1, reportedDiags.size());
        assertEquals(1, handle.lastDiagnostics().warningCount());

        // Broken reload must fail atomically and preserve old snapshot
        Files.writeString(cfg, "host: \"ok\"\nport: 999999\n", StandardCharsets.UTF_8);
        assertThrows(ConfigDiagnostics.ValidationException.class, handle::prepareReload);
        assertEquals("api.aether.gg:9090", handle.get());
    }

    @Test
    void configDirectoryHandleSeedsSyncsReloadsAtomicallyAndSupportsSkipInvalid(@TempDir Path dir) throws Exception {
        Path packDir = dir.resolve("quests");
        record QuestDef(String id, QuestType type, int amount) {}

        ConfigEntryParser<QuestDef> parser = (id, root, diag) -> {
            if (!root.boolValue("enabled", true)) return null;
            QuestType type = diag.requireEnum(root, "type", QuestType.class, QuestType.MINE);
            int amount = diag.requireIntInRange(root, "amount", 1, 10_000, 1);
            return new QuestDef(id, type, amount);
        };

        ConfigDirectoryHandle<QuestDef> pack = ConfigDirectoryHandle.builder("quest-pack", packDir, parser)
                .defaultFile("daily/mining.yml", utf8("type: MINE\namount: 32\n"))
                .defaultFile("weekly/boss.yaml", utf8("type: KILL\namount: 5\n"))
                .defaultFile("disabled.yml", utf8("enabled: false\ntype: CRAFT\namount: 1\n"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .build();

        assertEquals(2, pack.size());
        assertEquals(List.of("daily/mining", "weekly/boss"), List.copyOf(pack.get().keySet()));
        assertEquals(32, pack.find("daily/mining").amount());
        assertNull(pack.find("disabled"));

        try (ComponentContainer container = ComponentContainer.root("DirTest", ex -> { throw new AssertionError(ex); })) {
            container.register(ConfigDirectoryHandle.class, pack);

            // Break TWO files simultaneously -> FAIL_FAST_ALL reports both in one failure and keeps old pack!
            Files.writeString(packDir.resolve("daily/mining.yml"), "type: BAD_TYPE\namount: 10\n", StandardCharsets.UTF_8);
            Files.writeString(packDir.resolve("weekly/boss.yaml"), "type: KILL\namount: -9\n", StandardCharsets.UTF_8);

            ReloadReport.Failure fail = assertInstanceOf(ReloadReport.Failure.class, container.reloadAll());
            assertEquals("prepare", fail.phase());
            String joined = String.join("\n", fail.errors());
            assertTrue(joined.contains("daily/mining.yml"));
            assertTrue(joined.contains("weekly/boss.yaml"));
            assertEquals(32, pack.find("daily/mining").amount());

            // SKIP_INVALID policy loads valid files while skipping broken ones and capturing diagnostics
            Files.writeString(packDir.resolve("daily/mining.yml"), "type: CRAFT\namount: 4\n", StandardCharsets.UTF_8);
            ConfigDirectoryHandle<QuestDef> lenient = ConfigDirectoryHandle.builder("quest-lenient", packDir, parser)
                    .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.SKIP_INVALID)
                    .build();
            assertEquals(1, lenient.size());
            assertEquals(QuestType.CRAFT, lenient.find("daily/mining").type());
            assertNull(lenient.find("weekly/boss"));
            assertTrue(lenient.lastDiagnostics().hasErrors());
            assertTrue(lenient.lastDiagnostics().formatReport().contains("weekly/boss.yaml"));
        }
    }

    @Test
    void highVolumeParallelLoadIncrementalCacheSameSecondGuardStreamingAndDiagCap(@TempDir Path dir) throws Exception {
        // 1. Diagnostic overflow cap prevents memory/log storms on mass failures
        ConfigDiagnostics capped = new ConfigDiagnostics(10);
        for (int i = 0; i < 1_000; i++) {
            capped.error(SourceSpan.ofSource("file-" + i + ".yml"), "amount", "bad");
        }
        assertEquals(1_000, capped.errorCount());
        assertEquals(10, capped.entries().size());
        assertEquals(990, capped.suppressedCount());
        assertTrue(capped.formatReport().contains("... and 990 more issue(s) suppressed"));

        // 2. Generate 1,500 real YAML files across 10 nested subdirectories (backdated 10s for incremental test)
        Path packDir = dir.resolve("massive-pack");
        FileTime oldTime = FileTime.from(Instant.now().minusSeconds(10));
        for (int s = 0; s < 10; s++) {
            Path sub = packDir.resolve("sub-0" + s);
            Files.createDirectories(sub);
            for (int f = 0; f < 150; f++) {
                Path p = sub.resolve(String.format("item-%04d.yml", f));
                Files.writeString(p, "type: MINE\namount: " + (s * 150 + f + 1) + "\n", StandardCharsets.UTF_8);
                Files.setLastModifiedTime(p, oldTime);
            }
        }

        try (BackgroundIoExecutor io = new BackgroundIoExecutor("cfg-stress-io", 16);
             ComponentContainer container = ComponentContainer.root("Stress", ex -> { throw new AssertionError(ex); })) {
            ConfigDirectoryHandle<Integer> pack = ConfigDirectoryHandle.<Integer>builder(
                            "massive", packDir, (id, root, diag) -> root.intValue("amount", 0)
                    )
                    .ioExecutor(io)
                    .parallelism(8)
                    .build();
            container.registerReloadable(pack);

            assertEquals(1_500, pack.size());
            assertEquals(0, pack.lastCacheHits());
            assertEquals(1_500, pack.lastParsedFiles());
            assertEquals(6, pack.find("sub-00/item-0005"));

            // Modify 1 file and reload asynchronously -> 1,499 cache hits, only 1 file re-parsed!
            Path target = packDir.resolve("sub-00/item-0005.yml");
            Files.writeString(target, "type: MINE\namount: 99\n", StandardCharsets.UTF_8);
            assertInstanceOf(ReloadReport.Success.class, container.reloadAllAsync(io).get(10, TimeUnit.SECONDS));
            assertEquals(99, pack.find("sub-00/item-0005"));
            assertEquals(1_499, pack.lastCacheHits());
            assertEquals(1, pack.lastParsedFiles());

            // Same-second, identical-byte-length edit ("99" -> "88") must NOT serve stale cache!
            Files.writeString(target, "type: MINE\namount: 88\n", StandardCharsets.UTF_8);
            assertInstanceOf(ReloadReport.Success.class, container.reloadAllAsync(io).get(10, TimeUnit.SECONDS));
            assertEquals(88, pack.find("sub-00/item-0005"));

            // 3. Bounded-memory streaming parallel scanner processes all 1,500 files without buffering all paths
            AtomicInteger streamed = new AtomicInteger();
            long count = ConfigDirectoryScanner.streamProcess(packDir, true, io, 4, 32, file -> {
                YamlSection sec = YamlLoader.loadFile(file.relativePath(), file.path(), YamlLoadOptions.FAST_NO_SPANS, null);
                if (sec.intValue("amount", 0) > 0) streamed.incrementAndGet();
            });
            assertEquals(1_500L, count);
            assertEquals(1_500, streamed.get());
        }
    }

    @Test
    void lazyConfigDirectoryProvidesO1ColdStartShardingRevalidationNegativeCacheAndTraversalGuard(@TempDir Path dir) throws Exception {
        Path root = dir.resolve("sharded-10m");
        Path shardAb = root.resolve("ab");
        Files.createDirectories(shardAb);
        Path fileAb = shardAb.resolve("ab1234.yml");
        Files.writeString(fileAb, "name: \"Emerald Blade\"\nlevel: 12\n", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(fileAb, FileTime.from(Instant.now().minusSeconds(10)));

        AtomicInteger parses = new AtomicInteger();
        LazyConfigDirectory<String> lazy = LazyConfigDirectory.<String>builder("items-lazy", root, (id, sec, diag) -> {
                    parses.incrementAndGet();
                    return sec.string("name", "") + ":" + sec.intValue("level", 0);
                })
                .pathResolver(id -> root.resolve(id.substring(0, Math.min(2, id.length()))).resolve(id + ".yml"))
                .maxCachedEntries(64)
                .revalidateOnRead(true)
                .build();

        // Zero disk scans & zero parses on cold start!
        assertEquals(0, parses.get());
        assertEquals(0L, lazy.estimatedCachedCount());

        // First read parses once; second read hits Caffeine + mtime unchanged
        assertEquals("Emerald Blade:12", lazy.get("ab1234"));
        assertEquals("Emerald Blade:12", lazy.get("ab1234"));
        assertEquals(1, parses.get());

        // Async read returns warm value without extra parse
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("lazy-io", 4);
             ComponentContainer container = ComponentContainer.root("LazyTest", ex -> { throw new AssertionError(ex); })) {
            container.registerReloadable(lazy);
            assertEquals("Emerald Blade:12", lazy.getAsync("ab1234", io).get(5, TimeUnit.SECONDS));
            assertEquals(1, parses.get());

            // Missing ID is negatively cached and returns null cleanly
            assertNull(lazy.get("zz9999"));
            assertEquals(1, parses.get());

            // Editing file on disk is picked up automatically by revalidateOnRead
            Files.writeString(fileAb, "name: \"Ruby Blade\"\nlevel: 25\n", StandardCharsets.UTF_8);
            assertEquals("Ruby Blade:25", lazy.get("ab1234"));
            assertEquals(2, parses.get());

            // Reloadable invalidates entire cache in O(1)
            assertInstanceOf(ReloadReport.Success.class, container.reloadAllAsync(io).get(5, TimeUnit.SECONDS));
            assertEquals("Ruby Blade:25", lazy.get("ab1234"));
            assertEquals(3, parses.get());
        }

        // Strict path traversal protection
        assertThrows(IllegalArgumentException.class, () -> lazy.get("../escape"));
        assertThrows(IllegalArgumentException.class, () -> lazy.get("/abs/path"));
        assertThrows(IllegalArgumentException.class, () -> lazy.get(".hidden"));
        assertThrows(IllegalArgumentException.class, () -> lazy.get("bad\\slash"));

        // 16-virtual-thread concurrent cold stampede must coalesce into exactly ONE disk parse!
        Path fileCd = root.resolve("cd/cd7777.yml");
        Files.createDirectories(fileCd.getParent());
        Files.writeString(fileCd, "name: \"Mythril\"\nlevel: 99\n", StandardCharsets.UTF_8);
        AtomicInteger stampedeParses = new AtomicInteger();
        LazyConfigDirectory<String> singleFlight = LazyConfigDirectory.<String>builder("stampede", root, (id, sec, diag) -> {
                    stampedeParses.incrementAndGet();
                    return sec.string("name", "") + ":" + sec.intValue("level", 0);
                })
                .pathResolver(id -> root.resolve(id.substring(0, 2)).resolve(id + ".yml"))
                .build();
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("stampede-io", 16)) {
            List<java.util.concurrent.CompletableFuture<String>> futures = new ArrayList<>(16);
            for (int i = 0; i < 16; i++) futures.add(singleFlight.getAsync("cd7777", io));
            for (var f : futures) assertEquals("Mythril:99", f.get(5, TimeUnit.SECONDS));
            assertEquals(1, stampedeParses.get());
        }
    }

    @Test
    void compiledPackCacheAcceleratesColdRestartSkipsInterpolatedFilesAndSelfHealsCorruption(@TempDir Path dir) throws Exception {
        Path packDir = dir.resolve("cold-restart-pack");
        FileTime oldTime = FileTime.from(Instant.now().minusSeconds(10));
        for (int s = 0; s < 8; s++) {
            Path sub = packDir.resolve("s" + s);
            Files.createDirectories(sub);
            for (int f = 0; f < 125; f++) {
                Path p = sub.resolve(String.format("e-%03d.yml", f));
                String content = (s == 0 && f == 0)
                        ? "label: \"${COLD_ENV_TEST:env-default}\"\nval: 777\n"
                        : "label: \"$price-" + s + "-" + f + "\"\nval: " + (s * 125 + f) + "\n";
                Files.writeString(p, content, StandardCharsets.UTF_8);
                Files.setLastModifiedTime(p, oldTime);
            }
        }

        record PackItem(String label, int val) {}
        PackCodec<PackItem> codecV1 = new PackCodec<>() {
            @Override public int schemaVersion() { return 1; }
            @Override public void write(DataOutput out, PackItem v) throws IOException {
                out.writeUTF(v.label());
                out.writeInt(v.val());
            }
            @Override public PackItem read(DataInput in) throws IOException {
                return new PackItem(in.readUTF(), in.readInt());
            }
        };
        ConfigEntryParser<PackItem> parser = (id, sec, diag) ->
                new PackItem(sec.string("label", ""), sec.intValue("val", 0));

        try (BackgroundIoExecutor io = new BackgroundIoExecutor("cold-io", 8)) {
            // 1. First cold boot: parses all 1,000 files and writes .cache/pack.bin
            ConfigDirectoryHandle<PackItem> boot1 = ConfigDirectoryHandle.builder("pack-boot1", packDir, parser)
                    .ioExecutor(io).parallelism(8).compiledCache(codecV1).build();
            assertEquals(1_000, boot1.size());
            assertEquals(0, boot1.lastCacheHits());
            assertEquals(1_000, boot1.lastParsedFiles());
            Path cacheFile = packDir.resolve(".cache/pack.bin");
            assertTrue(Files.isRegularFile(cacheFile));

            // 2. Second cold boot (brand-new handle!): 999 binary hits, only the 1 env-interpolated file re-parsed!
            ConfigDirectoryHandle<PackItem> boot2 = ConfigDirectoryHandle.builder("pack-boot2", packDir, parser)
                    .ioExecutor(io).parallelism(8).compiledCache(codecV1).build();
            assertEquals(1_000, boot2.size());
            assertEquals(999, boot2.lastCacheHits());
            assertEquals(1, boot2.lastParsedFiles());
            assertEquals("env-default", boot2.find("s0/e-000").label());
            assertEquals(new PackItem("$price-7-124", 999), boot2.find("s7/e-124"));

            // 3. Corrupted cache file (CRC32 mismatch) falls back gracefully without crashing
            byte[] corrupted = Files.readAllBytes(cacheFile);
            corrupted[corrupted.length - 1] ^= (byte) 0xFF;
            Files.write(cacheFile, corrupted);
            ConfigDirectoryHandle<PackItem> boot3 = ConfigDirectoryHandle.builder("pack-boot3", packDir, parser)
                    .ioExecutor(io).parallelism(8).compiledCache(codecV1).build();
            assertEquals(1_000, boot3.size());
            assertEquals(0, boot3.lastCacheHits());
            assertEquals(1_000, boot3.lastParsedFiles());

            // 4. Schema version bump automatically invalidates v1 cache
            PackCodec<PackItem> codecV2 = new PackCodec<>() {
                @Override public int schemaVersion() { return 2; }
                @Override public void write(DataOutput out, PackItem v) throws IOException { codecV1.write(out, v); }
                @Override public PackItem read(DataInput in) throws IOException { return codecV1.read(in); }
            };
            ConfigDirectoryHandle<PackItem> boot4 = ConfigDirectoryHandle.builder("pack-boot4", packDir, parser)
                    .ioExecutor(io).parallelism(8).compiledCache(codecV2).build();
            assertEquals(0, boot4.lastCacheHits());
            assertEquals(1_000, boot4.lastParsedFiles());
        }
    }

    private static Supplier<InputStream> utf8(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return () -> new ByteArrayInputStream(bytes);
    }
}
