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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConfigFrameworkTest {

    enum QuestType {
        MINE,
        KILL,
        CRAFT
    }

    @Test
    void directoryPublicationRollsBackTheBindingAlongsideItsEntries(@TempDir Path folder) throws Exception {
        var file = folder.resolve("one.yml");
        Files.writeString(file, "amount: 1\n");
        var calls = new java.util.ArrayList<Integer>();
        var pack = ConfigDirectoryHandle.<Integer>builder("pack", folder, (id, root, diag) -> root.intValue("amount", 0))
                .onCommit(values -> {
                    calls.add(values.get("one"));
                    if (values.get("one") == 2) throw new IllegalStateException("binding failed");
                }).build();
        try (var root = ComponentContainer.root("directory", error -> {})) {
            root.registerReloadable(pack);
            Files.writeString(file, "amount: 2\n");
            pack.invalidateCache();
            assertInstanceOf(ReloadReport.Failure.class, root.reloadAll());
            assertEquals(1, pack.find("one"));
            assertEquals(java.util.List.of(2, 1), calls);
        }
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

        // Verify YamlCodec catches malformed numeric strings & floats for int/long/double
        YamlSection badNums = YamlLoader.parseString("bad.yml", "port: abc\nfrac: 1.5\nrate: nope\n", YamlLoadOptions.DEFAULT, null);
        ConfigDiagnostics numDiag = new ConfigDiagnostics();
        assertNull(YamlCodec.intRange(1, 65535).decode(badNums.asNode().child("port"), numDiag));
        assertNull(YamlCodec.longRange(1L, 100L).decode(badNums.asNode().child("frac"), numDiag));
        assertNull(YamlCodec.doubleRange(0.0D, 10.0D).decode(badNums.asNode().child("rate"), numDiag));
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
        record ObjectiveDef(QuestType type, int amount) {}
        record QuestFile(String title, int rewardCoins, List<ObjectiveDef> objectives) {}
        YamlCodec<ObjectiveDef> objCodec = YamlCodec.record(
                YamlCodec.enumOf(QuestType.class).required("type"),
                YamlCodec.intRange(1, 1000).required("amount"),
                ObjectiveDef::new
        );
        YamlCodec<QuestFile> questCodec = YamlCodec.record(
                YamlCodec.NON_BLANK_STRING.required("title"),
                YamlCodec.INT.optional("reward-coins", 0),
                YamlCodec.listOf(objCodec).required("objectives"),
                QuestFile::new
        );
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
        assertNull(questCodec.decode(root, diag));

        assertEquals(3, diag.errorCount());
        assertEquals(1, diag.warningCount());

        String report = diag.formatReport();
        assertTrue(report.contains("quests/daily.yml:1:1 (title)"));
        assertTrue(report.contains("quests/daily.yml:2:1 (reward-coims): Unknown key 'reward-coims'. Did you mean 'reward-coins'?"));
        assertTrue(report.contains("quests/daily.yml:6:5 (objectives[1].type): Unknown value 'KIL'"));
        assertTrue(report.contains("Did you mean 'KILL'?"));
        assertTrue(report.contains("quests/daily.yml:7:5 (objectives[1].amount): Expected integer in [1, 1000]"));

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
        YamlCodec<String> svcCodec = YamlCodec.record(
                YamlCodec.NON_BLANK_STRING.required("host"),
                YamlCodec.intRange(1, 65535).optional("port", 8080),
                (host, port) -> host + ":" + port
        );

        ConfigHandle<String> handle = ConfigHandle.ofCodec("svc-cfg", cfg, svcCodec)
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
        YamlCodec<QuestType> typeCodec = YamlCodec.enumOf(QuestType.class);
        YamlCodec<Integer> amountCodec = YamlCodec.intRange(1, 10_000);

        ConfigDirectoryHandle.EntryParser<QuestDef> parser = (id, root, diag) -> {
            if (!root.boolValue("enabled", true)) return null;
            YamlNode.Mapping m = root.asNode();
            YamlNode typeNode = m.child("type");
            YamlNode amtNode = m.child("amount");
            QuestType type = typeNode != null ? typeCodec.decode(typeNode, diag) : QuestType.MINE;
            Integer amount = amtNode != null ? amountCodec.decode(amtNode, diag) : Integer.valueOf(1);
            return (type != null && amount != null) ? new QuestDef(id, type, amount) : null;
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
            assertTrue(joined.contains("daily/mining.yml"), () -> "Unexpected errors: " + joined);
            assertTrue(joined.contains("weekly/boss.yaml"), () -> "Unexpected errors: " + joined);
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
    void highVolumeParallelLoadIncrementalCacheSameSecondGuardAndDiagCap(@TempDir Path dir) throws Exception {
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
        ConfigDirectoryHandle.BinaryCodec<PackItem> codecV1 = new ConfigDirectoryHandle.BinaryCodec<>() {
            @Override public int schemaVersion() { return 1; }
            @Override public void write(DataOutput out, PackItem v) throws IOException {
                out.writeUTF(v.label());
                out.writeInt(v.val());
            }
            @Override public PackItem read(DataInput in) throws IOException {
                return new PackItem(in.readUTF(), in.readInt());
            }
        };
        ConfigDirectoryHandle.EntryParser<PackItem> parser = (id, sec, diag) ->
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
            ConfigDirectoryHandle.BinaryCodec<PackItem> codecV2 = new ConfigDirectoryHandle.BinaryCodec<>() {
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

    @Test
    void weightedPoolParsesScalarsListsMappingsNamespacedIdsAndWarnsOnInvalidWeights() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        YamlSection doc = YamlLoader.parseString("pool.yml", """
                entries:
                  - "minecraft:stone"
                  - "idle_orbit:2.5"
                  - id: "ns:action_1"
                    weight: 3.0
                  - "bad_zero:0"
                  - id: "missing_weight"
                    weight: -1.0
                """, YamlLoadOptions.DEFAULT, diag);
        WeightedPool pool = WeightedPool.parseNode(doc.asNode().child("entries"), diag);
        assertEquals(List.of("minecraft:stone", "idle_orbit", "ns:action_1"), pool.ids());
        assertEquals(3, pool.size());
        assertTrue(diag.warningCount() >= 2, diag::formatReport);
        assertEquals(0, diag.errorCount(), diag::formatReport);
        assertEquals("single", WeightedPool.ofSingle(" Single ").pick(java.util.concurrent.ThreadLocalRandom.current()));
        assertTrue(WeightedPool.EMPTY.isEmpty());
    }

    @Test
    void weightedPoolFailsFastOnInvalidMappingWeightAndDiagnosticsMergeReusesEntries() {
        YamlSection badDoc = YamlLoader.parseString("bad-pool.yml", """
                entries:
                  - id: "idle_spin"
                    weight: "bad"
                """, YamlLoadOptions.DEFAULT, null);
        YamlNode entriesNode = badDoc.asNode().child("entries");

        // 1-arg throwing overload must fail fast instead of washing invalid weight to 1.0
        ConfigDiagnostics.ValidationException ex = assertThrows(
                ConfigDiagnostics.ValidationException.class,
                () -> WeightedPool.parseNode(entriesNode)
        );
        assertTrue(ex.getMessage().contains("Expected finite number"), ex::getMessage);

        // 2-arg diagnostics overload records error and does not add entry with fallback weight
        ConfigDiagnostics diag = new ConfigDiagnostics();
        WeightedPool parsed = WeightedPool.parseNode(entriesNode, diag);
        assertTrue(diag.hasErrors(), diag::formatReport);
        assertTrue(parsed.isEmpty());

        // Non-null diagnostics contract fails fast on null
        assertThrows(NullPointerException.class, () -> WeightedPool.parseNode(entriesNode, null));
        assertThrows(NullPointerException.class, () -> WeightedPool.parseList(List.of("a"), null));

        // ConfigDiagnostics#merge preserves exact Entry instances without re-allocation
        ConfigDiagnostics merged = new ConfigDiagnostics();
        merged.merge(diag);
        assertEquals(diag.entries().size(), merged.entries().size());
        assertSame(diag.entries().getFirst(), merged.entries().getFirst());
    }

    private static Supplier<InputStream> utf8(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return () -> new ByteArrayInputStream(bytes);
    }
}
