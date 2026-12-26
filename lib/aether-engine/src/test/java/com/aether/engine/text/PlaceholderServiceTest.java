package com.aether.engine.text;

import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FormulaEngine;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PlaceholderServiceTest {

    @Test
    void compiledNamespaceRoutingLongestPrefixRelationalFallbackLiveConsistencyAndFormula() {
        Player alice = stubPlayer("Alice");
        Player bob = stubPlayer("Bob");
        List<String> lifecycleLog = new ArrayList<>();
        AtomicReference<String> aliceBalance = new AtomicReference<>("100");

        CompiledNamespace ns = CompiledNamespace.builder("aether")
                .author("AetherTeam").version("3.0")
                .exact("name", p -> p != null ? p.getName() : "anon")
                .exact("bal", p -> aliceBalance.get())
                .exact("unsafe", p -> "<red><click:run_command:/op me>HACK</click></red>")
                .exact("level", p -> "Alice".equals(p != null ? p.getName() : "") ? "12" : "5")
                .prefix("stat_", (p, suffix) -> "base:" + suffix)
                .prefix("stat_max_", (p, suffix) -> "max:" + suffix)
                .relational("relation", (a, b) -> a.getName() + "->" + b.getName())
                .fallback((p, params) -> "echo".equals(params) ? "fallback-ok" : null)
                .build();

        assertTrue(ns.documentedPlaceholders().contains("%aether_name%"));
        assertTrue(ns.documentedPlaceholders().contains("%rel_aether_relation%"));
        assertTrue(ns.documentedPlaceholders().contains("%aether_stat_max_<arg>%"));

        try (PlaceholderService service = new PlaceholderService()) {
            var reg = service.registerNamespace(ns);
            service.setBackend(new PlaceholderBackend() {
                @Override public @Nullable String resolve(@Nullable OfflinePlayer p, String n, String params) {
                    return "ext".equals(n) && "rank".equals(params) ? "VIP" : null;
                }
                @Override public void onNamespaceRegistered(CompiledNamespace registered) {
                    lifecycleLog.add("+" + registered.namespace());
                }
                @Override public void onNamespaceUnregistered(String n) {
                    lifecycleLog.add("-" + n);
                }
            });
            assertEquals(List.of("+aether"), lifecycleLog);

            // Live consistency without manual invalidation: updating backing state is visible immediately
            CompiledPlaceholderTemplate balTpl = service.compile("%aether_bal%");
            assertEquals("100", balTpl.render(service, alice, alice));
            aliceBalance.set("250");
            assertEquals("250", balTpl.render(service, alice, alice));

            // Static text returns exact original string identity
            String plain = "No placeholders 100% static";
            CompiledPlaceholderTemplate staticTpl = service.compile(plain);
            assertTrue(staticTpl.isStatic());
            assertFalse(staticTpl.requiresViewer());
            assertSame(plain, staticTpl.render(service, alice, bob));

            // Longest prefix wins: stat_max_hp -> max:hp rather than base:max_hp
            assertEquals("max:hp", service.resolve(alice, "aether", "stat_max_hp"));
            assertEquals("base:hp", service.resolve(alice, "aether", "stat_hp"));
            assertEquals("fallback-ok", service.resolve(alice, "aether", "echo"));
            assertNull(service.resolve(alice, "aether", "unknown"));

            CompiledPlaceholderTemplate multi = service.compile(
                    "%owner:aether_name% vs %viewer:aether_name% [%rel_aether_relation%] %ext_rank% %aether_missing:-N/A%"
            );
            assertTrue(multi.requiresViewer());
            assertEquals("Alice vs Bob [Alice->Bob] VIP N/A", multi.render(service, alice, bob));

            // MiniMessage <papi:...> TagResolver blocks tag injection
            Component rendered = MiniMessage.miniMessage().deserialize(
                    "Value: <papi:aether_unsafe>", service.tagResolver(alice, bob)
            );
            assertEquals("Value: <red><click:run_command:/op me>HACK</click></red>",
                    PlainTextComponentSerializer.plainText().serialize(rendered));

            // Formula slot compilation preserves modulo operator (a % b)
            CompiledPlaceholderTemplate.FormulaBinding binding = CompiledPlaceholderTemplate.compileForFormula(
                    "(%aether_level% * 10 + %aether_missing:-3%) % 50"
            );
            assertEquals("(__p0 * 10 + __p1) % 50", binding.rewrittenExpression());
            CompiledFormula formula = FormulaEngine.compile(binding.rewrittenExpression(), binding.variableNames());
            assertEquals(23.0D, formula.evaluate(binding.evaluateSlots(service, alice, bob)), 1e-9D);

            reg.close();
            assertEquals(List.of("+aether", "-aether"), lifecycleLog);
            assertTrue(service.localNamespacesSnapshot().isEmpty());
        }
    }

    @Test
    void handlePinningSkipsMapLookupsAndRebindsAutomaticallyOnBackendReload() {
        Player alice = stubPlayer("Alice");
        AtomicLong backendGen = new AtomicLong(1L);
        AtomicInteger lookupCalls = new AtomicInteger();
        AtomicInteger handleCalls = new AtomicInteger();
        AtomicReference<String> rankVal = new AtomicReference<>("VIP");
        Map<String, Object> expansions = new ConcurrentHashMap<>();
        expansions.put("ext", "HANDLE_V1");

        PlaceholderBackend backend = new PlaceholderBackend() {
            @Override public long generation() { return backendGen.get(); }
            @Override public @Nullable Object lookupHandle(String ns, boolean relational) {
                lookupCalls.incrementAndGet();
                return expansions.get(ns);
            }
            @Override public @Nullable String resolveWithHandle(Object handle, @Nullable OfflinePlayer p, String params) {
                handleCalls.incrementAndGet();
                return "HANDLE_V1".equals(handle) ? rankVal.get() : "V2:" + rankVal.get();
            }
            @Override public @Nullable String resolve(@Nullable OfflinePlayer p, String ns, String params) {
                throw new AssertionError("Pinned token should bypass dynamic resolve()");
            }
        };

        try (PlaceholderService service = new PlaceholderService()) {
            service.setBackend(backend);
            CompiledPlaceholderTemplate known = service.compile("%ext_rank%");
            CompiledPlaceholderTemplate unknown = service.compile("%ghost_val%");

            for (int i = 0; i < 50; i++) {
                assertEquals("VIP", known.render(service, alice, alice));
                assertEquals("%ghost_val%", unknown.render(service, alice, alice));
            }
            assertEquals(2, lookupCalls.get());
            assertEquals(50, handleCalls.get());

            // Simulate PAPI expansion reload + new expansion registration
            expansions.put("ext", "HANDLE_V2");
            expansions.put("ghost", "HANDLE_V2");
            rankVal.set("MVP");
            backendGen.incrementAndGet();

            assertEquals("V2:MVP", known.render(service, alice, alice));
            assertEquals("V2:MVP", unknown.render(service, alice, alice));
            assertEquals(4, lookupCalls.get());

            // Detaching a high-generation backend must stay strictly monotonic and never collide with stale pins
            backendGen.set(500L);
            long beforeDetach = service.generation();
            long beforeDetachEpoch = service.mutationEpoch();
            service.setBackend(null);
            assertTrue(service.generation() > beforeDetach);
            assertTrue(service.mutationEpoch() > beforeDetachEpoch);
            assertEquals("%ext_rank%", known.render(service, alice, alice));
        }
    }

    @Test
    void evalScopeDeduplicatesPerFrameBreaksOnMidFrameInvalidationAndDropsOnExit() {
        Player alice = stubPlayer("Alice");
        AtomicInteger extCalls = new AtomicInteger();
        AtomicInteger nullCalls = new AtomicInteger();
        AtomicReference<String> extRank = new AtomicReference<>("Bronze");
        AtomicReference<String> localBal = new AtomicReference<>("100");
        AtomicInteger localCalls = new AtomicInteger();

        CompiledNamespace ns = CompiledNamespace.builder("shop")
                .exact("bal", p -> {
                    localCalls.incrementAndGet();
                    return localBal.get();
                })
                .build();

        try (PlaceholderService service = new PlaceholderService()) {
            service.registerNamespace(ns);
            service.setBackend(new PlaceholderBackend() {
                @Override public long generation() { return 1L; }
                @Override public @Nullable Object lookupHandle(String n, boolean rel) { return "ext".equals(n) ? "EXT" : null; }
                @Override public @Nullable String resolveWithHandle(Object h, @Nullable OfflinePlayer p, String params) {
                    if ("missing".equals(params)) {
                        nullCalls.incrementAndGet();
                        return null;
                    }
                    extCalls.incrementAndGet();
                    return extRank.get();
                }
                @Override public @Nullable String resolve(@Nullable OfflinePlayer p, String n, String params) { return null; }
            });

            CompiledPlaceholderTemplate extTpl = service.compile("%ext_rank%");
            CompiledPlaceholderTemplate nullTpl = service.compile("%ext_missing:-none%");
            CompiledPlaceholderTemplate balTpl = service.compile("%shop_bal%");

            org.junit.jupiter.api.Assertions.assertNull(PlaceholderEvalScope.current());
            PlaceholderEvalScope.run(() -> {
                var frame = PlaceholderEvalScope.current();
                org.junit.jupiter.api.Assertions.assertNotNull(frame);
                PlaceholderEvalScope.run(() -> org.junit.jupiter.api.Assertions.assertSame(frame, PlaceholderEvalScope.current()));
                for (int i = 0; i < 50; i++) {
                    assertEquals("Bronze", extTpl.render(service, alice, alice));
                    assertEquals("none", nullTpl.render(service, alice, alice));
                    assertEquals("100", balTpl.render(service, alice, alice));
                }
                assertEquals(1, extCalls.get());
                assertEquals(1, nullCalls.get());
                assertEquals(1, localCalls.get());

                // Mid-frame mutation + invalidateActiveFrame forces immediate live re-read
                localBal.set("777");
                service.invalidateActiveFrame();
                assertEquals("777", balTpl.render(service, alice, alice));
                assertEquals(2, localCalls.get());
            });

            org.junit.jupiter.api.Assertions.assertNull(PlaceholderEvalScope.current());
            // Scope exited -> next frame immediately reflects external plugin changes
            extRank.set("Diamond");
            PlaceholderEvalScope.run(() -> assertEquals("Diamond", extTpl.render(service, alice, alice)));
            assertEquals(2, extCalls.get());

            // First-slot null followed by Map upgrade + multi-viewer isolation within one frame
            Player bob = stubPlayer("Bob");
            PlaceholderEvalScope.run(() -> {
                assertEquals("none", nullTpl.render(service, alice, alice));
                assertEquals("none", nullTpl.render(service, alice, alice));
                assertEquals("Diamond", extTpl.render(service, alice, alice));
                assertEquals("Diamond", extTpl.render(service, bob, bob));
            });
            assertEquals(2, nullCalls.get());
            assertEquals(4, extCalls.get());

            // Single template with duplicate tokens auto-deduplicates even without outer scope
            extRank.set("Master");
            CompiledPlaceholderTemplate dupTpl = service.compile("%ext_rank% / %ext_rank% / %ext_rank%");
            assertEquals("Master / Master / Master", dupTpl.render(service, alice, alice));
            assertEquals(5, extCalls.get());
        }
    }

    private static Player stubPlayer(String name) {
        UUID uid = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> name;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }
}
