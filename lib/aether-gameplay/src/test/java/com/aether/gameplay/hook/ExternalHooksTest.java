package com.aether.gameplay.hook;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ExternalHooksTest {

    @Test
    void numericLimitPolicyEnforcesPrecedenceAndPermissionServiceCachesWithEventInvalidation() throws Exception {
        NumericLimitPolicy policy = new NumericLimitPolicy(
                "max-minions",
                "aether.minions.",
                "aether.minions.bypass",
                Map.of("aether.vip", 12, "aether.mvp", 20),
                4
        );

        // 1. Default fallback
        assertEquals(4, policy.resolve(p -> false, UserMeta.EMPTY, Map.of()));
        // 2. Prefix scan chooses highest numeric suffix
        assertEquals(15, policy.resolve(p -> false, UserMeta.EMPTY, Map.of("aether.minions.8", true, "aether.minions.15", true, "aether.minions.99", false)));
        // 3. Explicit tier beats lower prefix
        assertEquals(20, policy.resolve("aether.mvp"::equals, UserMeta.EMPTY, Map.of("aether.minions.10", true)));
        // 4. O(1) meta key beats explicit tier & prefix
        UserMeta metaCap = new UserMeta("vip", Set.of("vip"), "[VIP]", null, 50, Map.of("max-minions", "35"));
        assertEquals(35, policy.resolve("aether.mvp"::equals, metaCap, Map.of("aether.minions.10", true)));
        // 5. Bypass permission returns Integer.MAX_VALUE
        assertEquals(Integer.MAX_VALUE, policy.resolve("aether.minions.bypass"::equals, metaCap, Map.of()));
        // 6. Unlimited token in meta or prefix
        assertEquals(Integer.MAX_VALUE, policy.resolve(p -> false, UserMeta.EMPTY, Map.of("aether.minions.unlimited", true)));

        // PermissionService caching + invalidation
        UUID aliceId = UUID.randomUUID();
        Player alice = stubPlayer(aliceId);
        AtomicInteger metaLoads = new AtomicInteger();
        AtomicReference<UserMeta> currentMeta = new AtomicReference<>(metaCap);
        PermissionService.Backend fakeBackend = new PermissionService.Backend() {
            @Override public boolean isLuckPerms() { return true; }
            @Override public boolean hasPermission(Player p, String perm) { return false; }
            @Override public CompletableFuture<Boolean> hasPermissionAsync(UUID id, String perm) { return CompletableFuture.completedFuture(true); }
            @Override public UserMeta userMeta(Player p) { metaLoads.incrementAndGet(); return currentMeta.get(); }
            @Override public CompletableFuture<UserMeta> userMetaAsync(UUID id) { return CompletableFuture.completedFuture(currentMeta.get()); }
            @Override public Map<String, Boolean> effectivePermissions(Player p) { return Map.of(); }
            @Override public void close() {}
        };

        try (PermissionService perms = new PermissionService(fakeBackend, (p, r) -> r.run(), Duration.ofMinutes(5))) {
            assertTrue(perms.isLuckPermsBacked());
            assertEquals(35, perms.resolveNumericLimit(alice, policy));
            assertEquals(35, perms.resolveNumericLimit(alice, policy));
            assertEquals(1, metaLoads.get());

            currentMeta.set(new UserMeta("mvp", Set.of("mvp"), "[MVP]", null, 100, Map.of("max-minions", "50")));
            perms.invalidate(aliceId);
            assertEquals(50, perms.resolveNumericLimit(alice, policy));
            assertEquals("mvp", perms.primaryGroup(alice));
            assertEquals(2, metaLoads.get());
            assertTrue(perms.hasPermissionAsync(aliceId, "any.perm").get());
        }
    }

    @Test
    void batchCheckerAndPermissionCatalogCacheDeduplicateLargeScansWithLiveRecalcInvalidation() {
        UUID aliceId = UUID.randomUUID();
        UUID bobId = UUID.randomUUID();
        Player alice = stubPlayer(aliceId);
        Player bob = stubPlayer(bobId);
        AtomicInteger batchSnapshots = new AtomicInteger();
        AtomicReference<Set<String>> alicePerms = new AtomicReference<>(Set.of("pets.cat", "pets.wolf"));

        PermissionService.Backend fakeBackend = new PermissionService.Backend() {
            @Override public boolean isLuckPerms() { return true; }
            @Override public boolean hasPermission(Player p, String perm) { return false; }
            @Override public java.util.function.Predicate<String> batchChecker(Player p) {
                batchSnapshots.incrementAndGet();
                Set<String> granted = p.getUniqueId().equals(aliceId) ? alicePerms.get() : Set.of("pets.cat");
                return granted::contains;
            }
            @Override public CompletableFuture<Boolean> hasPermissionAsync(UUID id, String perm) { return CompletableFuture.completedFuture(false); }
            @Override public UserMeta userMeta(Player p) { return UserMeta.EMPTY; }
            @Override public CompletableFuture<UserMeta> userMetaAsync(UUID id) { return CompletableFuture.completedFuture(UserMeta.EMPTY); }
            @Override public Map<String, Boolean> effectivePermissions(Player p) { return Map.of(); }
            @Override public void close() {}
        };

        record PetDef(String id, @org.jspecify.annotations.Nullable String perm) {}
        List<PetDef> catalog = List.of(
                new PetDef("free", null),
                new PetDef("cat", "pets.cat"),
                new PetDef("wolf", "pets.wolf"),
                new PetDef("dragon", "pets.dragon")
        );

        try (PermissionService perms = new PermissionService(fakeBackend, (p, r) -> r.run(), Duration.ofMinutes(10));
             PermissionCatalogCache<PetDef> petCache = perms.createCatalogCache()) {

            // First call captures 1 single batch snapshot across the whole catalog
            List<PetDef> alice1 = petCache.getOrFilter(alice, 1L, catalog, PetDef::perm);
            List<PetDef> alice2 = petCache.getOrFilter(alice, 1L, catalog, PetDef::perm);
            assertEquals(List.of("free", "cat", "wolf"), alice1.stream().map(PetDef::id).toList());
            assertEquals(alice1, alice2);
            assertEquals(1, batchSnapshots.get());

            List<PetDef> bob1 = petCache.getOrFilter(bob, 1L, catalog, PetDef::perm);
            assertEquals(List.of("free", "cat"), bob1.stream().map(PetDef::id).toList());
            assertEquals(2, batchSnapshots.get());

            // Player buys "dragon" -> LuckPerms UserDataRecalculateEvent fires -> only Alice's slice refreshes immediately!
            alicePerms.set(Set.of("pets.cat", "pets.wolf", "pets.dragon"));
            perms.handleUserRecalculate(aliceId);
            List<PetDef> alice3 = petCache.getOrFilter(alice, 1L, catalog, PetDef::perm);
            assertEquals(List.of("free", "cat", "wolf", "dragon"), alice3.stream().map(PetDef::id).toList());
            assertEquals(3, batchSnapshots.get());

            // Bob's cached slice remained completely untouched
            assertEquals(List.of("free", "cat"), petCache.getOrFilter(bob, 1L, catalog, PetDef::perm).stream().map(PetDef::id).toList());
            assertEquals(3, batchSnapshots.get());

            // Catalog reload (revision 1 -> 2) triggers re-filter cleanly
            petCache.getOrFilter(alice, 2L, catalog, PetDef::perm);
            assertEquals(4, batchSnapshots.get());
        }
    }

    @Test
    void blueMapHookReplaysDesiredSnapshotOnReloadAndCleansUpOnClose() {
        UUID worldId = UUID.randomUUID();
        List<String> backendOps = new ArrayList<>();
        BlueMapHook.Backend fakeBackend = new BlueMapHook.Backend() {
            boolean closed;
            @Override public boolean isAvailable() { return !closed; }
            @Override public void syncMarkerSet(UUID w, MapMarkerSetSpec s, Map<String, MapMarkerSpec> m) {
                backendOps.add("syncSet:" + s.id() + ":" + m.size());
            }
            @Override public void removeMarkerSet(UUID w, String setId) { backendOps.add("rmSet:" + setId); }
            @Override public void putMarker(UUID w, MapMarkerSetSpec s, MapMarkerSpec m) { backendOps.add("put:" + s.id() + ":" + m.id()); }
            @Override public void removeMarker(UUID w, String setId, String markerId) { backendOps.add("rm:" + setId + ":" + markerId); }
            @Override public void close() { closed = true; backendOps.add("close"); }
        };

        MapMarkerSpec.ShapeStyle style = new MapMarkerSpec.ShapeStyle(
                MapColor.ofRgb(0x00FFAA), MapColor.ofRgba(0x00FFAA, 0.25F), 2, false
        );
        try (BlueMapHook hook = new BlueMapHook(fakeBackend)) {
            assertTrue(hook.isAvailable());
            hook.defineMarkerSet(worldId, MapMarkerSetSpec.of("islands", "Skyblock Islands"));
            hook.putMarker(worldId, "islands", new MapMarkerSpec.PoiMarkerSpec("spawn", "Spawn", "Center", 0, 64, 0, null));
            hook.putMarker(worldId, "islands", MapMarkerSpec.ShapeMarkerSpec.rect("is_1", "Alice Island", null, -50, -50, 50, 50, 64.0F, style));
            hook.putMarker(worldId, "islands", MapMarkerSpec.ExtrudeMarkerSpec.rect("is_2", "Bob Island", null, 100, 100, 200, 200, 0.0F, 128.0F, style));

            assertEquals(1, hook.markerSetCount());
            assertEquals(3, hook.markerCount(worldId, "islands"));
            assertEquals(1, hook.snapshotAll().size());

            hook.removeMarker(worldId, "islands", "spawn");
            assertEquals(2, hook.markerCount(worldId, "islands"));

            // Simulates BlueMap enabling after AetherLib STARTUP: replays entire desired-state snapshot
            List<String> replayed = new ArrayList<>();
            hook.attachBackend(new BlueMapHook.Backend() {
                @Override public boolean isAvailable() { return true; }
                @Override public void syncMarkerSet(UUID w, MapMarkerSetSpec s, Map<String, MapMarkerSpec> m) {
                    replayed.add(s.id() + ":" + m.size());
                }
                @Override public void removeMarkerSet(UUID w, String setId) {}
                @Override public void putMarker(UUID w, MapMarkerSetSpec s, MapMarkerSpec m) {}
                @Override public void removeMarker(UUID w, String setId, String markerId) {}
                @Override public void close() { backendOps.add("close-replayed"); }
            });
            assertEquals(List.of("islands:2"), replayed);

            hook.clearMarkerSet(worldId, "islands");
            assertEquals(0, hook.markerCount(worldId, "islands"));
        }
        assertFalse(fakeBackend.isAvailable());
        assertEquals("close-replayed", backendOps.getLast());
    }

    private static Player stubPlayer(UUID uid) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "isOnline" -> true;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }
}
