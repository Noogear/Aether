package com.aether.sky.app;

import com.aether.engine.spatial.SpatialProbe;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.CombatProtectionService.TeamRelation;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.gameplay.protection.ProtectionProvider;
import com.aether.gameplay.protection.ProviderDecision;
import com.aether.gameplay.protection.RegionIdentity;
import com.aether.gameplay.protection.RegionQuotaProvider;
import com.aether.sky.api.Island;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.UUID;

/** Adapts Sky island protection, team relations, and quotas into AetherLib gameplay SPIs. */
final class ProtectionBridge implements ProtectionProvider, RegionQuotaProvider, CombatProtectionService.TeamRelationProvider {

    private record FlagPair(String primary, @Nullable String secondary) {}

    private static final FlagPair BREAK_DEFAULT = new FlagPair("break", null);
    private static final FlagPair BREAK_SPAWNER = new FlagPair("spawner", null);
    private static final FlagPair BREAK_BEACON = new FlagPair("beacon", null);
    private static final FlagPair BREAK_HOPPER = new FlagPair("hopper", null);

    private static final Map<ProtectionAction, FlagPair> ACTION_FLAGS = Map.ofEntries(
            Map.entry(ProtectionAction.PLACE, new FlagPair("place", null)),
            Map.entry(ProtectionAction.INTERACT, new FlagPair("interact", null)),
            Map.entry(ProtectionAction.OPEN_CONTAINER, new FlagPair("container", null)),
            Map.entry(ProtectionAction.CUSTOM_BLOCK_PLACE, new FlagPair("place", "custom")),
            Map.entry(ProtectionAction.CUSTOM_BLOCK_BREAK, new FlagPair("break", "custom")),
            Map.entry(ProtectionAction.CUSTOM_BLOCK_INTERACT, new FlagPair("custom", null)),
            Map.entry(ProtectionAction.FURNITURE_PLACE, new FlagPair("place", "furniture")),
            Map.entry(ProtectionAction.FURNITURE_BREAK, new FlagPair("break", "furniture")),
            Map.entry(ProtectionAction.FURNITURE_INTERACT, new FlagPair("furniture", null)),
            Map.entry(ProtectionAction.CREATE_SHOP, new FlagPair("manage", null)),
            Map.entry(ProtectionAction.TRADE_SHOP, new FlagPair("trade", null)),
            Map.entry(ProtectionAction.DAMAGE_ENTITY, new FlagPair("damage_entity", null)),
            Map.entry(ProtectionAction.DAMAGE_PLAYER, new FlagPair("pvp", null))
    );

    private final SkyRuntime sky;
    private final ProtectionGate gate;

    ProtectionBridge(SkyRuntime sky, ProtectionGate gate) {
        this.sky = sky;
        this.gate = gate;
    }

    @Override public String id() { return "aethersky"; }
    @Override public int priority() { return 50; }

    @Override
    public TeamRelation relation(Entity first, Entity second) {
        if (!(first instanceof Player a) || !(second instanceof Player b)) return TeamRelation.NEUTRAL;
        Island island = sky.member(a.getUniqueId());
        return island != null && island.sameIsland(sky.member(b.getUniqueId()))
                ? TeamRelation.SAME_TEAM : TeamRelation.NEUTRAL;
    }

    @Override
    public int quotaCap(RegionIdentity region, String key) {
        if (!"island".equals(region.scope()) || !"members".equals(key)) return -1;
        return sky.config.limits().defaultMembers();
    }

    @Override
    public @Nullable RegionIdentity resolveRegion(World world, int x, int y, int z) {
        if (!sky.skyWorlds.managed(world)) return null;
        Island island = gate.active(x, z);
        return island == null ? null : island.region();
    }

    @Override
    public ProviderDecision evaluate(UUID player, World world, int x, int y, int z, ProtectionAction action) {
        return evaluate(null, player, world, x, y, z, action);
    }

    @Override
    public ProviderDecision evaluate(
            @Nullable Player onlinePlayer, UUID player, World world, int x, int y, int z, ProtectionAction action
    ) {
        if (!sky.skyWorlds.managed(world)) return ProviderDecision.ABSTAIN;
        Island island = gate.active(x, z);
        if (island == null) return ProviderDecision.DENY;
        FlagPair pair = resolveFlags(world, x, y, z, action);
        if (pair == null) return ProviderDecision.DENY;
        IslandData data = sky.repo.cached(island.id());
        if (data == null) return ProviderDecision.DENY;
        String denied = sky.flags.denied(data, player, pair.primary(), pair.secondary());
        if (denied == null) return ProviderDecision.ALLOW;
        return (onlinePlayer != null && gate.bypass(onlinePlayer, data, denied))
                ? ProviderDecision.ALLOW : ProviderDecision.DENY;
    }

    @Override
    public void onCommittedAction(
            UUID playerId, World world, int blockX, int blockY, int blockZ, ProtectionAction action
    ) {
        if (!sky.skyWorlds.managed(world)) return;
        Island island = gate.active(blockX, blockZ);
        ChunkJournal journal = sky.journal;
        if (journal != null && island != null) {
            journal.mark(island.id(), world, blockX, blockZ);
        }
    }

    @Override
    public @Nullable Component denyReason(
            UUID playerId, World world, int x, int y, int z, ProtectionAction action
    ) {
        if (!sky.skyWorlds.managed(world)) return null;
        Player viewer = Bukkit.getServer() != null ? Bukkit.getPlayer(playerId) : null;
        if (viewer == null) return null;
        var entry = sky.ready() ? sky.repo.directory.atEntry(x, z) : null;
        if (entry == null) {
            return sky.message(viewer, "protection", sky.text(viewer, "outside"), sky.text(viewer, "inside"));
        }
        if (entry.frozen) {
            return sky.message(viewer, "access.frozen");
        }
        Island island = entry.island;
        FlagPair pair = resolveFlags(world, x, y, z, action);
        String key = pair == null ? "break" : pair.primary();
        IslandData data = sky.repo.cached(island.id());
        String denied = data == null ? key : sky.flags.denied(data, playerId, key, pair == null ? null : pair.secondary());
        String role = sky.roleName(viewer, sky.role(island.id(), playerId));
        return sky.message(viewer, "protection", role, sky.text(viewer, "permission", denied == null ? key : denied));
    }

    private @Nullable FlagPair resolveFlags(World world, int x, int y, int z, ProtectionAction action) {
        if (action == ProtectionAction.BREAK) {
            if (y < world.getMinHeight() || y >= world.getMaxHeight()
                    || !sky.plugin.scheduler().isOnBlockThread(world, x, z)) {
                return null;
            }
            var type = SpatialProbe.blockTypeIfLoaded(world, x, y, z);
            if (type == null) return null;
            return switch (type) {
                case SPAWNER, TRIAL_SPAWNER -> BREAK_SPAWNER;
                case BEACON -> BREAK_BEACON;
                case HOPPER -> BREAK_HOPPER;
                default -> BREAK_DEFAULT;
            };
        }
        return ACTION_FLAGS.get(action);
    }
}
