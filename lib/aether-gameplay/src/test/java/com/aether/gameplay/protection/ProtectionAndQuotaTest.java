package com.aether.gameplay.protection;

import com.aether.core.kernel.ResourceScope;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scoreboard.Scoreboard;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ProtectionAndQuotaTest {

    @Test
    void protectionServiceEvaluatesSpiLiveCachesProbeFallbackAndFiltersPreMonitorListeners() {
        World world = stubWorld(UUID.randomUUID(), "sky", true);
        UUID playerId = UUID.randomUUID();
        Player onlinePlayer = stubPlayer(playerId, world, GameMode.SURVIVAL, false);
        AtomicInteger spiEvalCount = new AtomicInteger();
        AtomicInteger probeEvalCount = new AtomicInteger();
        AtomicReference<ProviderDecision> islandDecision = new AtomicReference<>(ProviderDecision.ALLOW);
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
                @Override public ProviderDecision evaluate(UUID p, World w, int x, int y, int z, ProtectionAction a) {
                    spiEvalCount.incrementAndGet();
                    return islandDecision.get();
                }
            });

            ProtectionVerdict allowed1 = service.canPerform(playerId, world, 1, 64, 1, ProtectionAction.BREAK);
            ProtectionVerdict allowed2 = service.canPerform(playerId, world, 1, 64, 1, ProtectionAction.BREAK);
            assertTrue(allowed1.allowed());
            assertEquals("island", allowed1.providerId());
            assertEquals(allowed1, allowed2);
            assertEquals(2, spiEvalCount.get());

            // Instant live reflection when player is kicked/revoked without needing invalidatePlayer
            islandDecision.set(ProviderDecision.DENY);
            assertFalse(service.canPerform(playerId, world, 1, 64, 1, ProtectionAction.BREAK).allowed());
            islandDecision.set(ProviderDecision.ALLOW);

            // Lower-priority DENY still vetoes ALLOW immediately
            var denyReg = service.registerProvider(new ProtectionProvider() {
                @Override public String id() { return "spawn"; }
                @Override public int priority() { return 1; }
                @Override public ProviderDecision evaluate(UUID p, World w, int x, int y, int z, ProtectionAction a) {
                    return x == 1 ? ProviderDecision.DENY : ProviderDecision.ABSTAIN;
                }
                @Override public @Nullable Component denyReason(UUID p, World w, int x, int y, int z, ProtectionAction a) {
                    return Component.text("Spawn protected");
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
    void combatServiceHandlesPvpGameRulePetsProjectilesTeamsAndFallback() {
        World pvpOn = stubWorld(UUID.randomUUID(), "arena", true);
        World pvpOff = stubWorld(UUID.randomUUID(), "hub", false);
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
                @Override public ProviderDecision evaluate(UUID p, World w, int x, int y, int z, ProtectionAction a) {
                    return a == ProtectionAction.DAMAGE_PLAYER ? ProviderDecision.DENY : ProviderDecision.ABSTAIN;
                }
            });
            assertFalse(combat.canDamage(alice, bob, false));
        }
    }

    @Test
    void regionQuotaServiceAggregatesCapsAcrossModesAndHandlesOverflow() {
        World world = stubWorld(UUID.randomUUID(), "islands", true);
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

    @Test
    void managedBlockServiceProtectsBlocksHandlesTempOverlapAndWritesRecoveryJournal(@TempDir Path tempDir) {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId, "world", true);
        Player player = stubPlayer(UUID.randomUUID(), world, GameMode.SURVIVAL, false);
        Path journal = tempDir.resolve("temp-blocks.bin");
        Plugin plugin = stubPlugin();

        AtomicReference<BlockData> stateHolder = new AtomicReference<>(stubBlockData("minecraft:stone"));
        AtomicReference<Block> stoneRef = new AtomicReference<>();
        World worldWithBlock = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> worldId;
                    case "getName" -> "world";
                    case "getBlockAt" -> stoneRef.get();
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> worldId.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        Block stoneBlock = stubBlock(worldWithBlock, 10, 64, 20, Material.STONE, stateHolder, false);
        stoneRef.set(stoneBlock);
        Block bedrockBlock = stubBlock(worldWithBlock, 11, 64, 20, Material.BEDROCK, new AtomicReference<>(stubBlockData("minecraft:bedrock")), false);
        Block chestBlock = stubBlock(worldWithBlock, 12, 64, 20, Material.CHEST, new AtomicReference<>(stubBlockData("minecraft:chest")), true);

        List<Runnable> scheduledExpiries = new ArrayList<>();
        ManagedBlockService.ChunkDispatch stubDispatch = new ManagedBlockService.ChunkDispatch() {
            @Override public void runAtBlock(World w, int bx, int bz, Runnable task) { task.run(); }
            @Override public ResourceScope.Registration runAtChunkDelayed(World w, int cx, int cz, long d, Runnable task) {
                scheduledExpiries.add(task);
                return () -> scheduledExpiries.remove(task);
            }
        };

        try (ManagedBlockService service = new ManagedBlockService(
                     plugin, stubDispatch, null, journal, ProtectionAndQuotaTest::stubBlockData
             )) {
            // Managed block protection & break guard + listener filtering
            var reg = service.protect("chests", worldWithBlock, 10, 64, 20, (p, b) -> false);
            assertTrue(service.isProtected(worldId, 10, 64, 20));
            ManagedBlockListener listener = new ManagedBlockListener(service);
            BlockBreakEvent breakEv = new BlockBreakEvent(stoneBlock, player);
            listener.onBlockBreak(breakEv);
            assertTrue(breakEv.isCancelled());

            List<Block> exploded = new ArrayList<>(List.of(stoneBlock, bedrockBlock));
            listener.onBlockExplode(new BlockExplodeEvent(stoneBlock, stoneBlock.getState(), exploded, 0.0F, org.bukkit.ExplosionResult.DESTROY));
            assertEquals(1, exploded.size());
            assertEquals(bedrockBlock, exploded.getFirst());

            reg.close();
            assertEquals(0, service.managedCount());

            // Temporary block rejects bedrock & TileState
            assertEquals(0L, service.placeTemporary(bedrockBlock, stubBlockData("minecraft:ice"), 0L));
            assertEquals(0L, service.placeTemporary(chestBlock, stubBlockData("minecraft:ice"), 0L));

            // Overlapping temporary placements preserve the original "minecraft:stone" and monotonic tokens
            long tok1 = service.placeTemporary(stoneBlock, stubBlockData("minecraft:ice"), 20L);
            assertNotEquals(0L, tok1);
            assertEquals("minecraft:ice", stateHolder.get().getAsString());
            assertEquals(1, scheduledExpiries.size());

            long tok2 = service.placeTemporary(stoneBlock, stubBlockData("minecraft:packed_ice"), 40L);
            assertTrue(tok2 > tok1);
            assertEquals("minecraft:packed_ice", stateHolder.get().getAsString());
            // Old expiry task cancelled, only new expiry task remains
            assertEquals(1, scheduledExpiries.size());

            // Journal contains single original stone entry
            List<TempBlockJournal.SavedBlock> saved = TempBlockJournal.read(journal);
            assertEquals(1, saved.size());
            assertEquals("minecraft:stone", saved.getFirst().blockData());

            // Stale token 1 cannot prematurely restore; expiry callback for token 2 restores original stone
            assertFalse(service.restoreByTokenForTest(worldWithBlock, 10, 64, 20, tok1));
            assertEquals("minecraft:packed_ice", stateHolder.get().getAsString());
            scheduledExpiries.removeFirst().run();
            assertEquals("minecraft:stone", stateHolder.get().getAsString());
            assertEquals(0, service.temporaryCount());
        }
    }

    private static World stubWorld(UUID uid, String name, boolean pvp) {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> uid;
                    case "getName" -> name;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static World stubWorldWithBlock(UUID uid, String name, Block block) {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> uid;
                    case "getName" -> name;
                    case "getBlockAt" -> block;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Player stubPlayer(UUID uid, World world, GameMode mode, boolean invulnerable) {
        Scoreboard emptyBoard = (Scoreboard) Proxy.newProxyInstance(
                Scoreboard.class.getClassLoader(), new Class<?>[]{Scoreboard.class},
                (p, m, a) -> "getEntityTeam".equals(m.getName()) ? null : null
        );
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "getWorld" -> world;
                    case "getLocation" -> new Location(world, 1, 64, 1);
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

    private static Block stubBlock(
            World world, int x, int y, int z, Material type, AtomicReference<BlockData> data, boolean tileState
    ) {
        Class<?>[] stateIfaces = tileState ? new Class<?>[]{TileState.class} : new Class<?>[]{BlockState.class};
        BlockState state = (BlockState) Proxy.newProxyInstance(BlockState.class.getClassLoader(), stateIfaces,
                (p, m, a) -> "equals".equals(m.getName()) ? p == a[0] : null);
        return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[]{Block.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWorld" -> world;
                    case "getX" -> x;
                    case "getY" -> y;
                    case "getZ" -> z;
                    case "getType" -> type;
                    case "getState" -> state;
                    case "getBlockData" -> data.get();
                    case "setBlockData" -> { data.set((BlockData) args[0]); yield null; }
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static BlockData stubBlockData(String asString) {
        return (BlockData) Proxy.newProxyInstance(BlockData.class.getClassLoader(), new Class<?>[]{BlockData.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAsString" -> asString;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> asString.hashCode();
                    case "toString" -> asString;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Plugin stubPlugin() {
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, m, a) -> "getName".equals(m.getName()) ? "AetherTest" : null);
    }
}
