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

import java.util.UUID;

/** Adapts Sky island protection, team relations, and quotas into AetherLib gameplay SPIs. */
final class ProtectionBridge implements ProtectionProvider, RegionQuotaProvider, CombatProtectionService.TeamRelationProvider {

    private record FlagPair(String primary, @Nullable String secondary) {}

    private static final FlagPair BREAK_DEFAULT = new FlagPair("break", null);
    private static final FlagPair BREAK_SPAWNER = new FlagPair("spawner", null);
    private static final FlagPair BREAK_BEACON = new FlagPair("beacon", null);
    private static final FlagPair BREAK_HOPPER = new FlagPair("hopper", null);
    private static final FlagPair PLACE_FLAG = new FlagPair("place", null);
    private static final FlagPair INTERACT_FLAG = new FlagPair("interact", null);
    private static final FlagPair CONTAINER_FLAG = new FlagPair("container", null);
    private static final FlagPair CUSTOM_PLACE = new FlagPair("place", "custom");
    private static final FlagPair CUSTOM_BREAK = new FlagPair("break", "custom");
    private static final FlagPair CUSTOM_INTERACT = new FlagPair("custom", null);
    private static final FlagPair FURNITURE_PLACE = new FlagPair("place", "furniture");
    private static final FlagPair FURNITURE_BREAK = new FlagPair("break", "furniture");
    private static final FlagPair FURNITURE_INTERACT = new FlagPair("furniture", null);
    private static final FlagPair MANAGE_FLAG = new FlagPair("manage", null);
    private static final FlagPair TRADE_FLAG = new FlagPair("trade", null);
    private static final FlagPair DAMAGE_ENTITY_FLAG = new FlagPair("damage_entity", null);
    private static final FlagPair PVP_FLAG = new FlagPair("pvp", null);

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
        if (island != null) {
            sky.storage().journal().mark(island.id(), world, blockX, blockZ);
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
        return switch (action) {
            case BREAK -> resolveBreak(world, x, y, z);
            case PLACE -> PLACE_FLAG;
            case INTERACT -> INTERACT_FLAG;
            case OPEN_CONTAINER -> CONTAINER_FLAG;
            case CUSTOM_BLOCK_PLACE -> CUSTOM_PLACE;
            case CUSTOM_BLOCK_BREAK -> CUSTOM_BREAK;
            case CUSTOM_BLOCK_INTERACT -> CUSTOM_INTERACT;
            case FURNITURE_PLACE -> FURNITURE_PLACE;
            case FURNITURE_BREAK -> FURNITURE_BREAK;
            case FURNITURE_INTERACT -> FURNITURE_INTERACT;
            case CREATE_SHOP -> MANAGE_FLAG;
            case TRADE_SHOP -> TRADE_FLAG;
            case DAMAGE_ENTITY -> DAMAGE_ENTITY_FLAG;
            case DAMAGE_PLAYER -> PVP_FLAG;
        };
    }

    private @Nullable FlagPair resolveBreak(World world, int x, int y, int z) {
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
}
