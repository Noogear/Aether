package com.aether.gameplay.permission;

import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link NumericLimitPolicy}, {@link PermissionService} caching and O(1) invalidation,
 * and {@link PermissionCatalogCache}.
 */
final class PermissionServiceTest {

    @Test
    void invalidationDetachesInFlightRequests() {
        UUID id = UUID.randomUUID();
        var slow = new CompletableFuture<UserMeta>();
        var calls = new AtomicInteger();
        var grants = new AtomicInteger();
        var queued = new CompletableFuture<Boolean>();
        PermissionService.Backend backend = new PermissionService.Backend() {
            @Override public boolean isLuckPerms() { return true; }
            @Override public boolean hasPermission(Player p, String key) { return false; }
            @Override public CompletableFuture<Boolean> hasPermissionAsync(UUID uid, String key) {
                return switch (grants.incrementAndGet()) {
                    case 1 -> queued;
                    case 2 -> CompletableFuture.failedFuture(new IllegalStateException("temporary"));
                    default -> CompletableFuture.completedFuture(false);
                };
            }
            @Override public UserMeta userMeta(Player p) { return UserMeta.EMPTY; }
            @Override public CompletableFuture<UserMeta> userMetaAsync(UUID uid) {
                return calls.incrementAndGet() == 1 ? slow : CompletableFuture.completedFuture(UserMeta.EMPTY);
            }
            @Override public Map<String, Boolean> effectivePermissions(Player p) { return Map.of(); }
            @Override public void close() {}
        };
        try (var service = new PermissionService(backend, (p, r) -> r.run(), Duration.ofMinutes(5))) {
            var initial = service.entitlementAsync(id, "fixed.vip");
            service.entitlementAsync(id, "fixed.vip").cancel(false);
            assertEquals(1, grants.get());
            service.invalidate(id);
            assertTrue(service.entitlementAsync(id, "fixed.vip").isCompletedExceptionally());
            assertFalse(service.entitlementAsync(id, "fixed.vip").join());
            queued.complete(true);
            assertTrue(initial.join());
            assertFalse(service.entitlementAsync(id, "fixed.vip").join());
            assertEquals(3, grants.get());
            service.invalidateAll();
            assertFalse(service.entitlementAsync(id, "fixed.vip").join());
            assertEquals(4, grants.get());
            var old = service.userMetaAsync(id);
            service.userMetaAsync(id).cancel(false);
            assertEquals(1, calls.get());
            service.invalidate(id);
            assertEquals(UserMeta.EMPTY, service.userMetaAsync(id).join());
            slow.complete(new UserMeta("old", Set.of("old"), null, null, 1, Map.of()));
            assertEquals("old", old.join().primaryGroup());
            assertEquals(UserMeta.EMPTY, service.userMetaAsync(id).join());
            assertEquals(2, calls.get());
        }
    }

    @Test
    void numericLimitPolicyEnforcesPrecedenceAndPermissionServiceCachesWithEventInvalidation() throws Exception {
        NumericLimitPolicy policy = new NumericLimitPolicy(
                "max-minions",
                "aether.minions.",
                "aether.minions.bypass",
                Map.of("aether.vip", 12, "aether.mvp", 20),
                4
        );

        assertEquals(4, policy.resolve(p -> false, UserMeta.EMPTY, Map.of()));
        assertEquals(15, policy.resolve(p -> false, UserMeta.EMPTY, Map.of("aether.minions.8", true, "aether.minions.15", true, "aether.minions.99", false)));
        assertEquals(20, policy.resolve("aether.mvp"::equals, UserMeta.EMPTY, Map.of("aether.minions.10", true)));
        UserMeta metaCap = new UserMeta("vip", Set.of("vip"), "[VIP]", null, 50, Map.of("max-minions", "35"));
        assertEquals(35, policy.resolve("aether.mvp"::equals, metaCap, Map.of("aether.minions.10", true)));
        assertEquals(Integer.MAX_VALUE, policy.resolve("aether.minions.bypass"::equals, metaCap, Map.of()));
        assertEquals(Integer.MAX_VALUE, policy.resolve(p -> false, UserMeta.EMPTY, Map.of("aether.minions.unlimited", true)));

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
            @Override public Predicate<String> batchChecker(Player p) {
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

        record PetDef(String id, @Nullable String perm) {}
        List<PetDef> catalog = List.of(
                new PetDef("free", null),
                new PetDef("cat", "pets.cat"),
                new PetDef("wolf", "pets.wolf"),
                new PetDef("dragon", "pets.dragon")
        );

        try (PermissionService perms = new PermissionService(fakeBackend, (p, r) -> r.run(), Duration.ofMinutes(10));
             PermissionCatalogCache<PetDef> petCache = perms.createCatalogCache()) {
            List<PetDef> alice1 = petCache.getOrFilter(alice, 1L, catalog, PetDef::perm);
            List<PetDef> alice2 = petCache.getOrFilter(alice, 1L, catalog, PetDef::perm);
            assertEquals(List.of("free", "cat", "wolf"), alice1.stream().map(PetDef::id).toList());
            assertEquals(alice1, alice2);
            assertEquals(1, batchSnapshots.get());

            List<PetDef> bob1 = petCache.getOrFilter(bob, 1L, catalog, PetDef::perm);
            assertEquals(List.of("free", "cat"), bob1.stream().map(PetDef::id).toList());
            assertEquals(2, batchSnapshots.get());

            alicePerms.set(Set.of("pets.cat", "pets.wolf", "pets.dragon"));
            perms.notifyUserRecalculated(aliceId);
            List<PetDef> alice3 = petCache.getOrFilter(alice, 1L, catalog, PetDef::perm);
            assertEquals(List.of("free", "cat", "wolf", "dragon"), alice3.stream().map(PetDef::id).toList());
            assertEquals(3, batchSnapshots.get());

            assertEquals(List.of("free", "cat"), petCache.getOrFilter(bob, 1L, catalog, PetDef::perm).stream().map(PetDef::id).toList());
            assertEquals(3, batchSnapshots.get());

            petCache.getOrFilter(alice, 2L, catalog, PetDef::perm);
            assertEquals(4, batchSnapshots.get());

            // Global invalidateAll() invalidates all attached PermissionCatalogCache slices in O(1)
            perms.invalidateAll();
            petCache.getOrFilter(alice, 2L, catalog, PetDef::perm);
            assertEquals(5, batchSnapshots.get());

            // installBackend swaps in a custom backend and detaching restores Bukkit fallback
            var reg = perms.installBackend(fakeBackend);
            assertTrue(perms.isLuckPermsBacked());
            reg.close();
            assertEquals(false, perms.isLuckPermsBacked());
        }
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
