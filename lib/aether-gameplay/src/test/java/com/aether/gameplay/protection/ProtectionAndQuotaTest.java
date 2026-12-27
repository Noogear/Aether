package com.aether.gameplay.protection;

import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.bukkit.scoreboard.Scoreboard;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ProtectionAndQuotaTest {

    @Test
    void protectionServiceEvaluatesSpiLiveCachesProbeFallbackAndFiltersPreMonitorListeners() {
        World world = stubWorld(UUID.randomUUID(), "sky");
        UUID playerId = UUID.randomUUID();
        Player onlinePlayer = stubPlayer(playerId, world, GameMode.SURVIVAL, false);
        AtomicInteger spiEvalCount = new AtomicInteger();
        AtomicInteger probeEvalCount = new AtomicInteger();
        AtomicReference<ProtectionVerdict> islandDecision = new AtomicReference<>(ProtectionVerdict.allowed("island"));
        AtomicReference<ProtectionVerdict> probeResult = new AtomicReference<>(ProtectionVerdict.EVENT_PROBE_DENY);

        try (ProtectionService service = new ProtectionService(
                true, Duration.ofSeconds(10), 256,
                (p, w, x, y, z, a) -> { probeEvalCount.incrementAndGet(); return probeResult.get(); }
        )) {
            // Layer 2: when no SPI claims the block, fallback probe runs and is short-TTL cached
            ProtectionVerdict firstProbe = service.canPerform(onlinePlayer, new Location(world, 1, 64, 1), ProtectionAction.BREAK);
            assertFalse(firstProbe.allowed());
            assertEquals(1, probeEvalCount.get());
            assertFalse(service.canPerform(onlinePlayer, new Location(world, 1, 64, 1), ProtectionAction.BREAK).allowed());
            assertEquals(1, probeEvalCount.get());

            // invalidatePlayer clears probe cache immediately
            probeResult.set(ProtectionVerdict.EVENT_PROBE_ALLOW);
            service.invalidatePlayer(playerId);
            assertTrue(service.canPerform(onlinePlayer, new Location(world, 1, 64, 1), ProtectionAction.BREAK).allowed());
            assertEquals(2, probeEvalCount.get());

            // Layer 1: SPI is evaluated live (zero stale delay on permission changes, pre-allocated allow verdict)
            var allowReg = service.registerProvider(new ProtectionProvider() {
                @Override public String id() { return "island"; }
                @Override public int priority() { return 10; }
                @Override public @Nullable ProtectionVerdict evaluate(
                        @Nullable Player online, UUID p, World w, int x, int y, int z, ProtectionAction a, boolean explain) {
                    spiEvalCount.incrementAndGet();
                    return islandDecision.get();
                }
            });

            ProtectionVerdict allowed1 = service.canPerform(playerId, world, 1, 64, 1, ProtectionAction.BREAK);
            ProtectionVerdict allowed2 = service.canPerform(playerId, world, 1, 64, 1, ProtectionAction.BREAK);
            assertTrue(allowed1.allowed());
            assertEquals("island", allowed1.providerId());
            assertSame(allowed1, allowed2);
            assertEquals(2, spiEvalCount.get());

            // Instant live reflection when player is kicked/revoked without needing invalidatePlayer
            islandDecision.set(ProtectionVerdict.denied("island", null));
            assertFalse(service.canPerform(playerId, world, 1, 64, 1, ProtectionAction.BREAK).allowed());
            islandDecision.set(ProtectionVerdict.allowed("island"));

            // Lower-priority DENY still vetoes ALLOW immediately
            var denyReg = service.registerProvider(new ProtectionProvider() {
                @Override public String id() { return "spawn"; }
                @Override public int priority() { return 1; }
                @Override public @Nullable ProtectionVerdict evaluate(
                        @Nullable Player online, UUID p, World w, int x, int y, int z, ProtectionAction a, boolean explain) {
                    return x == 1 ? ProtectionVerdict.denied(id(), Component.text("Spawn protected")) : null;
                }
            });

            ProtectionVerdict denied = service.canPerform(playerId, world, 1, 64, 1, ProtectionAction.BREAK);
            assertFalse(denied.allowed());
            assertEquals("spawn", denied.providerId());
            assertEquals(Component.text("Spawn protected"), denied.reason());

            denyReg.close();
            allowReg.close();
            assertEquals(0, service.providerCount());
            assertTrue(service.canPerform(playerId, world, 1, 64, 1, ProtectionAction.BREAK).allowed());
        }
    }

    @Test
    void authorizeProvidersSeparatesPreCheckAndCommittedActionsWithoutEventProbe() {
        World world = stubWorld(UUID.randomUUID(), "sky");
        UUID playerId = UUID.randomUUID();
        Player onlinePlayer = stubPlayer(playerId, world, GameMode.SURVIVAL, false);
        AtomicInteger probeCalls = new AtomicInteger();
        AtomicInteger committedCalls = new AtomicInteger();
        AtomicReference<ProtectionVerdict> decision = new AtomicReference<>(ProtectionVerdict.allowed("island"));
        Location loc = new Location(world, 3, 64, 5);

        try (ProtectionService service = new ProtectionService(
                true, Duration.ofSeconds(5), 128,
                (p, w, x, y, z, a) -> {
                    probeCalls.incrementAndGet();
                    return ProtectionVerdict.EVENT_PROBE_DENY;
                }
        )) {
            assertTrue(service.allowsProviders(onlinePlayer, loc, ProtectionAction.CUSTOM_BLOCK_PLACE));
            assertEquals(0, probeCalls.get());

            service.registerProvider(new ProtectionProvider() {
                @Override public String id() { return "island"; }
                @Override public int priority() { return 10; }
                @Override public @Nullable ProtectionVerdict evaluate(
                        @Nullable Player online, UUID p, World w, int x, int y, int z, ProtectionAction a, boolean explain) {
                    return decision.get();
                }
                @Override public void onCommittedAction(UUID p, World w, int x, int y, int z, ProtectionAction a) {
                    committedCalls.incrementAndGet();
                }
            });

            var otherCommits = new AtomicInteger();
            var explanations = new AtomicInteger();
            service.registerProvider(new ProtectionProvider() {
                @Override public String id() { return "first"; }
                @Override public int priority() { return 12; }
                @Override public ProtectionVerdict evaluate(
                        @Nullable Player online, UUID p, World w, int x, int y, int z, ProtectionAction a, boolean explain) {
                    assertSame(onlinePlayer, online);
                    if (explain) explanations.incrementAndGet();
                    return ProtectionVerdict.allowed(id());
                }
                @Override public void onCommittedAction(UUID p, World w, int x, int y, int z, ProtectionAction a) {
                    otherCommits.incrementAndGet();
                }
            });
            assertTrue(service.allowsProviders(onlinePlayer, loc, ProtectionAction.CUSTOM_BLOCK_PLACE));
            assertEquals(0, explanations.get());
            assertEquals("first", service.authorizeProviders(onlinePlayer, loc, ProtectionAction.CUSTOM_BLOCK_PLACE, true).providerId());
            assertEquals(1, explanations.get());
            assertEquals(0, otherCommits.get());
            assertEquals(0, committedCalls.get());
            assertTrue(service.authorizeProviders(onlinePlayer, loc, ProtectionAction.CUSTOM_BLOCK_PLACE, false).allowed());
            assertEquals(1, committedCalls.get());
            assertEquals(1, otherCommits.get());

            decision.set(ProtectionVerdict.denied("island", null));
            assertFalse(service.authorizeProviders(onlinePlayer, loc, ProtectionAction.CUSTOM_BLOCK_PLACE, false).allowed());
            assertEquals(1, committedCalls.get());
            assertEquals(1, otherCommits.get());
            assertEquals(0, probeCalls.get());
        }
    }

    @Test
    void combatServiceHandlesPvpGameRulePetsProjectilesTeamsAndFallback() {
        World pvpOn = stubWorld(UUID.randomUUID(), "arena");
        World pvpOff = stubWorld(UUID.randomUUID(), "hub");
        UUID aliceId = UUID.randomUUID();
        UUID bobId = UUID.randomUUID();

        Player alice = stubPlayer(aliceId, pvpOn, GameMode.SURVIVAL, false);
        Player bob = stubPlayer(bobId, pvpOn, GameMode.SURVIVAL, false);
        Player bobHub = stubPlayer(bobId, pvpOff, GameMode.SURVIVAL, false);
        Player creativeBob = stubPlayer(bobId, pvpOn, GameMode.CREATIVE, false);
        Entity aliceWolf = stubPet(UUID.randomUUID(), alice, aliceId, pvpOn);
        Entity aliceArrow = stubProjectile(UUID.randomUUID(), alice, pvpOn);

        try (ProtectionService protection = new ProtectionService(false, Duration.ofSeconds(1), 256);
             CombatProtectionService combat = new CombatProtectionService(protection, w -> !"hub".equals(w.getName()))) {

            assertFalse(combat.canDamage(alice, alice, true));
            assertFalse(combat.canDamage(alice, creativeBob, true));
            assertFalse(combat.canDamage(alice, bobHub, true));
            assertTrue(combat.canDamage(alice, bob, false));

            // Owner & tamed pet are SAME_TEAM; projectile resolves shooter
            assertEquals(CombatProtectionService.TeamRelation.SAME_TEAM, combat.relationBetween(alice, aliceWolf));
            assertFalse(combat.canDamage(aliceArrow, aliceWolf, false));
            assertTrue(combat.canDamage(aliceArrow, bob, false));

            // Custom TeamRelationProvider blocks friendly fire when allowFriendlyFire=false
            var teamReg = combat.registerTeamProvider(new CombatProtectionService.TeamRelationProvider() {
                @Override public String id() { return "island-team"; }
                @Override public CombatProtectionService.TeamRelation relation(Entity first, Entity second) {
                    return CombatProtectionService.TeamRelation.ALLY;
                }
            });
            assertFalse(combat.canDamage(alice, bob, false));
            assertTrue(combat.canDamage(alice, bob, true));
            teamReg.close();

            // Fallback delegates to ProtectionService when CombatProviders abstain
            protection.registerProvider(new ProtectionProvider() {
                @Override public String id() { return "safezone"; }
                @Override public @Nullable ProtectionVerdict evaluate(
                        @Nullable Player online, UUID p, World w, int x, int y, int z, ProtectionAction a, boolean explain) {
                    return a == ProtectionAction.DAMAGE_PLAYER ? ProtectionVerdict.denied(id(), null) : null;
                }
            });
            assertFalse(combat.canDamage(alice, bob, false));
        }
    }

    @Test
    void regionQuotaServiceAggregatesCapsAcrossModesAndHandlesOverflow() {
        World world = stubWorld(UUID.randomUUID(), "islands");
        UUID owner = UUID.randomUUID();
        RegionIdentity island = new RegionIdentity("island", "is-42", owner);

        try (RegionQuotaService quota = new RegionQuotaService()) {
            assertEquals("world:islands", quota.resolveRegion(world, 0, 64, 0).storageKey());

            quota.registerProvider(new RegionQuotaProvider() {
                @Override public String id() { return "base"; }
                @Override public int priority() { return 5; }
                @Override public @Nullable RegionIdentity resolveRegion(World w, int x, int y, int z) { return island; }
                @Override public int quotaCap(RegionIdentity region, String key) { return 10; }
            });
            quota.registerProvider(new RegionQuotaProvider() {
                @Override public String id() { return "vip"; }
                @Override public int priority() { return 20; }
                @Override public @Nullable RegionIdentity resolveRegion(World w, int x, int y, int z) { return null; }
                @Override public int quotaCap(RegionIdentity region, String key) { return 25; }
            });

            assertEquals(island, quota.resolveRegion(world, 10, 64, 10));
            assertEquals(25, quota.resolveCap(island, "minions", 5, RegionQuotaService.CapMergeMode.MAX));
            assertEquals(10, quota.resolveCap(island, "minions", 5, RegionQuotaService.CapMergeMode.MIN));
            assertEquals(25, quota.resolveCap(island, "minions", 5, RegionQuotaService.CapMergeMode.OVERRIDE));
            assertTrue(quota.canAdd(island, "minions", 20, 5, 5, RegionQuotaService.CapMergeMode.MAX));
            assertFalse(quota.canAdd(island, "minions", 20, 6, 5, RegionQuotaService.CapMergeMode.MAX));
            assertFalse(quota.canAdd(island, "minions", Integer.MAX_VALUE - 1, 5, 5, RegionQuotaService.CapMergeMode.MAX));
        }
    }

    private static World stubWorld(UUID uid, String name) {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> uid;
                    case "getName" -> name;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Player stubPlayer(UUID uid, World world, GameMode mode, boolean invulnerable) {
        Scoreboard emptyBoard = (Scoreboard) Proxy.newProxyInstance(
                Scoreboard.class.getClassLoader(), new Class<?>[]{Scoreboard.class},
                (p, m, a) -> null
        );
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "getWorld" -> world;
                    case "getLocation" -> new Location(world, 1, 64, 1);
                    case "getX" -> 1.0;
                    case "getY" -> 64.0;
                    case "getZ" -> 1.0;
                    case "getGameMode" -> mode;
                    case "isValid" -> !invulnerable;
                    case "isDead" -> false;
                    case "getScoreboard" -> emptyBoard;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Entity stubPet(UUID uid, Player owner, UUID ownerId, World world) {
        return (Entity) Proxy.newProxyInstance(Tameable.class.getClassLoader(), new Class<?>[]{Tameable.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "getWorld" -> world;
                    case "isValid" -> true;
                    case "isDead" -> false;
                    case "isTamed" -> true;
                    case "getOwner" -> owner;
                    case "getOwnerUniqueId" -> ownerId;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Entity stubProjectile(UUID uid, Player shooter, World world) {
        return (Entity) Proxy.newProxyInstance(Projectile.class.getClassLoader(), new Class<?>[]{Projectile.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "getWorld" -> world;
                    case "isValid" -> true;
                    case "isDead" -> false;
                    case "getShooter" -> shooter;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
