package com.aether.sky.app;

import com.aether.engine.spatial.SpatialProbe;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.CombatProtectionService.TeamRelation;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.gameplay.protection.ProtectionProvider;
import com.aether.gameplay.protection.ProtectionVerdict;
import com.aether.gameplay.protection.RegionIdentity;
import com.aether.gameplay.protection.RegionQuotaProvider;
import com.aether.sky.api.Island;
import com.aether.sky.app.ActionTargetClassifier.Key;
import com.aether.sky.app.ActionTargetClassifier.Match;
import com.aether.sky.app.IslandGridDirectory.Entry;
import com.aether.sky.app.IslandPermissions.Flag;
import com.aether.sky.app.policy.ProtectionRuleConfig.ActionSlot;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** Adapts Sky island protection, team relations, and quotas into AetherLib gameplay SPIs. */
final class ProtectionBridge implements ProtectionProvider, RegionQuotaProvider, CombatProtectionService.TeamRelationProvider {

    private static final String ID = "aethersky";
    private static final ProtectionVerdict ALLOW = ProtectionVerdict.allowed(ID);
    private static final ProtectionVerdict DENY = ProtectionVerdict.denied(ID, null);

    private final SkyRuntime sky;
    private final ProtectionGate gate;

    ProtectionBridge(SkyRuntime sky, ProtectionGate gate) {
        this.sky = sky;
        this.gate = gate;
    }

    @Override public String id() { return ID; }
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
        var entry = gate.active(x, z);
        return entry == null ? null : entry.island.region();
    }

    @Override
    public @Nullable ProtectionVerdict evaluate(
            @Nullable Player onlinePlayer, UUID player, World world, int x, int y, int z, ProtectionAction action, boolean explain
    ) {
        String key = sky.skyWorlds.canonicalKey(world);
        if (key == null) return null;
        var entry = gate.entry(x, z);
        if (entry == null || entry.frozen()) return deny(explain, onlinePlayer, player, entry, null);
        var data = sky.repo.cached(entry);
        if (data == null) return deny(explain, onlinePlayer, player, entry, null);
        var policy = sky.flags.policy(key);
        var c = policy.classifier();
        var pair = resolveFlags(c, onlinePlayer, world, x, y, z, action);
        if (pair == null) return deny(explain, onlinePlayer, player, entry, c.fixed(Key.BREAK).primary());
        var access = data.world(key);
        var denied = policy.denied(data, access, player, pair.primary(), pair.secondary());
        if (denied == null || onlinePlayer != null && gate.bypass(onlinePlayer, data, access, policy, denied)) return ALLOW;
        return deny(explain, onlinePlayer, player, entry, denied);
    }

    private ProtectionVerdict deny(boolean explain, @Nullable Player viewer, UUID player,
                                   @Nullable Entry entry, @Nullable Flag flag) {
        if (!explain) return DENY;
        if (viewer == null && Bukkit.getServer() != null) viewer = Bukkit.getPlayer(player);
        return viewer == null ? DENY : ProtectionVerdict.denied(ID, gate.denial(viewer, entry, flag));
    }

    private @Nullable Match resolveFlags(ActionTargetClassifier c, @Nullable Player onlinePlayer, World world,
                                         int x, int y, int z, ProtectionAction action) {
        return switch (action) {
            case BREAK, INTERACT -> resolveBlock(c, world, x, y, z, action == ProtectionAction.BREAK);
            case PLACE -> c.defaults(ActionSlot.PLACE);
            case OPEN_CONTAINER -> c.defaults(ActionSlot.OPEN_CONTAINER);
            case CUSTOM_BLOCK_PLACE, FURNITURE_PLACE ->
                    c.classifyCustomBlockAction(action, c.customPlace() ? identifyHandCustom(onlinePlayer) : null);
            case CUSTOM_BLOCK_BREAK, FURNITURE_BREAK ->
                    c.classifyCustomBlockAction(action, c.customBreak() ? identifyCustom(world, x, y, z) : null);
            case CUSTOM_BLOCK_INTERACT, FURNITURE_INTERACT ->
                    c.classifyCustomBlockAction(action, c.customInteract() ? identifyCustom(world, x, y, z) : null);
            case CREATE_SHOP -> c.fixed(Key.MANAGE);
            case TRADE_SHOP -> c.fixed(Key.TRADE);
            case DAMAGE_ENTITY -> c.defaults(ActionSlot.DAMAGE_ENTITY);
            case DAMAGE_PLAYER -> c.fixed(Key.PVP);
        };
    }

    private @Nullable Match resolveBlock(ActionTargetClassifier c, World world, int x, int y, int z, boolean breaking) {
        var type = blockType(world, x, y, z);
        if (type == null) return breaking ? null : c.defaults(ActionSlot.INTERACT_BLOCK);
        boolean custom = breaking ? c.customBreak() : c.customInteract();
        var id = custom ? gate.blocks.identify(world.getBlockAt(x, y, z)) : null;
        return breaking ? c.classifyBreak(type, id) : c.classifyInteractBlock(type, id);
    }

    private @Nullable String identifyHandCustom(@Nullable Player onlinePlayer) {
        if (onlinePlayer == null || !sky.plugin.scheduler().isOnEntityThread(onlinePlayer)) return null;
        var inv = onlinePlayer.getInventory();
        String main = gate.items.identify(inv.getItemInMainHand());
        return main != null ? main : gate.items.identify(inv.getItemInOffHand());
    }

    private @Nullable String identifyCustom(World world, int x, int y, int z) {
        return blockType(world, x, y, z) == null ? null : gate.blocks.identify(world.getBlockAt(x, y, z));
    }

    private @Nullable Material blockType(World world, int x, int y, int z) {
        if (y < world.getMinHeight() || y >= world.getMaxHeight()
                || !sky.plugin.scheduler().isOnBlockThread(world, x, z)) {
            return null;
        }
        return SpatialProbe.blockTypeIfLoaded(world, x, y, z);
    }
}
