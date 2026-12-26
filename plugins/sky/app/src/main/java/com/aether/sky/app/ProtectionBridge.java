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
import com.aether.sky.app.policy.ProtectionRuleConfig.FlagPair;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** Adapts Sky island protection, team relations, and quotas into AetherLib gameplay SPIs. */
final class ProtectionBridge implements ProtectionProvider, RegionQuotaProvider, CombatProtectionService.TeamRelationProvider {

    private static final FlagPair MANAGE_FLAG = FlagPair.of("manage");
    private static final FlagPair TRADE_FLAG = FlagPair.of("trade");
    private static final FlagPair PVP_FLAG = FlagPair.of("pvp");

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
        String worldKey = sky.skyWorlds.canonicalKey(world);
        if (worldKey == null) return ProviderDecision.ABSTAIN;
        Island island = gate.active(x, z);
        if (island == null) return ProviderDecision.DENY;
        FlagPair pair = resolveFlags(onlinePlayer, world, x, y, z, action);
        if (pair == null) return ProviderDecision.DENY;
        IslandData data = sky.repo.cached(island.id());
        if (data == null) return ProviderDecision.DENY;
        String denied = sky.flags.denied(data, worldKey, player, pair.primary(), pair.secondary());
        if (denied == null) return ProviderDecision.ALLOW;
        return (onlinePlayer != null && gate.bypass(onlinePlayer, data, worldKey, denied))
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
        String worldKey = sky.skyWorlds.canonicalKey(world);
        if (worldKey == null) return null;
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
        FlagPair pair = resolveFlags(viewer, world, x, y, z, action);
        String key = pair == null ? "break" : pair.primary();
        IslandData data = sky.repo.cached(island.id());
        String denied = data == null ? key
                : sky.flags.denied(data, worldKey, playerId, key, pair == null ? null : pair.secondary());
        String role = sky.roleName(viewer, sky.role(island.id(), playerId));
        String flagText = sky.flagLabel(viewer, denied == null ? key : denied);
        return sky.message(viewer, "protection", role, sky.text(viewer, "permission", flagText));
    }

    private @Nullable FlagPair resolveFlags(
            @Nullable Player onlinePlayer, World world, int x, int y, int z, ProtectionAction action
    ) {
        var vanilla = sky.flags.classifier().defaults().vanilla();
        return switch (action) {
            case BREAK -> resolveBreak(world, x, y, z);
            case PLACE -> vanilla.placeBlock();
            case INTERACT -> resolveInteract(world, x, y, z);
            case OPEN_CONTAINER -> vanilla.openContainer();
            case CUSTOM_BLOCK_PLACE, FURNITURE_PLACE ->
                    sky.flags.classifier().classifyCustomBlockAction(action, identifyHandCustom(onlinePlayer));
            case CUSTOM_BLOCK_BREAK, CUSTOM_BLOCK_INTERACT, FURNITURE_BREAK, FURNITURE_INTERACT ->
                    sky.flags.classifier().classifyCustomBlockAction(action, identifyCustom(world, x, y, z));
            case CREATE_SHOP -> MANAGE_FLAG;
            case TRADE_SHOP -> TRADE_FLAG;
            case DAMAGE_ENTITY -> vanilla.damageEntity();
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
        if (sky.flags.classifier().hasCustomBlockRules()) {
            return sky.flags.classifier().classifyBreak(world.getBlockAt(x, y, z), gate.blocks);
        }
        return sky.flags.classifier().classifyBreakMaterial(type);
    }

    private FlagPair resolveInteract(World world, int x, int y, int z) {
        if (y < world.getMinHeight() || y >= world.getMaxHeight()
                || !sky.plugin.scheduler().isOnBlockThread(world, x, z)) {
            return sky.flags.classifier().defaults().vanilla().interactBlock();
        }
        var type = SpatialProbe.blockTypeIfLoaded(world, x, y, z);
        if (type == null) return sky.flags.classifier().defaults().vanilla().interactBlock();
        if (sky.flags.classifier().hasCustomBlockRules()) {
            return sky.flags.classifier().classifyInteractBlock(world.getBlockAt(x, y, z), gate.blocks);
        }
        return sky.flags.classifier().classifyInteractMaterial(type);
    }

    private @Nullable String identifyHandCustom(@Nullable Player onlinePlayer) {
        if (onlinePlayer == null || !sky.flags.classifier().hasCustomBlockRules()) return null;
        if (!sky.plugin.scheduler().isOnEntityThread(onlinePlayer)) return null;
        var inv = onlinePlayer.getInventory();
        String main = gate.items.identify(inv.getItemInMainHand());
        return main != null ? main : gate.items.identify(inv.getItemInOffHand());
    }

    private @Nullable String identifyCustom(World world, int x, int y, int z) {
        if (!sky.flags.classifier().hasCustomBlockRules()) return null;
        if (y < world.getMinHeight() || y >= world.getMaxHeight()
                || !sky.plugin.scheduler().isOnBlockThread(world, x, z)) {
            return null;
        }
        if (SpatialProbe.blockTypeIfLoaded(world, x, y, z) == null) return null;
        return gate.blocks.identify(world.getBlockAt(x, y, z));
    }
}
