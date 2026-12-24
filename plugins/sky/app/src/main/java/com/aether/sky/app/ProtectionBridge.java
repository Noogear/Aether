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
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** Adapts Sky island protection, team relations, and quotas into AetherLib gameplay SPIs. */
final class ProtectionBridge implements ProtectionProvider, RegionQuotaProvider, CombatProtectionService.TeamRelationProvider {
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
        if (!sky.skyWorlds.managed(world)) return ProviderDecision.ABSTAIN;
        Island island = gate.active(x, z);
        if (island == null) return ProviderDecision.DENY;
        String key = switch (action) {
            case BREAK -> {
                if (y < world.getMinHeight() || y >= world.getMaxHeight()
                        || !sky.plugin.scheduler().isOnBlockThread(world, x, z)) yield null;
                var type = SpatialProbe.blockTypeIfLoaded(world, x, y, z);
                yield type == null ? null : ProtectionGate.breakKey(type);
            }
            case PLACE -> "place";
            case INTERACT -> "interact";
            case OPEN_CONTAINER -> "container";
            case CREATE_SHOP -> "manage";
            case TRADE_SHOP -> "trade";
            case DAMAGE_ENTITY -> "damage_entity";
            case DAMAGE_PLAYER -> "pvp";
        };
        if (key == null) return ProviderDecision.DENY;
        IslandData data = sky.repo.cached(island.id());
        return data != null && sky.flags.allowed(data, player, key) ? ProviderDecision.ALLOW : ProviderDecision.DENY;
    }
}
