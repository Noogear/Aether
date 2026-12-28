package com.aether.sky.app.protection;

import com.aether.engine.spatial.SpatialProbe;
import com.aether.gameplay.protection.CombatProtectionService.TeamRelation;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.gameplay.protection.ProtectionProvider;
import com.aether.gameplay.protection.ProtectionVerdict;
import com.aether.gameplay.protection.RegionIdentity;
import com.aether.gameplay.protection.RegionQuotaProvider;
import com.aether.sky.api.Island;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.ActionTargetClassifier.Match;
import com.aether.sky.app.permission.ActionTargetClassifier;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import com.aether.sky.app.world.WorldDirectory;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.function.IntSupplier;

/** Adapts Sky island protection, team relations, and quotas into AetherLib gameplay SPIs. */
final class SkyProtectionProvider implements ProtectionProvider, RegionQuotaProvider, CombatProtectionService.TeamRelationProvider {

    private static final String ID = "aethersky";
    private static final ProtectionVerdict ALLOW = ProtectionVerdict.allowed(ID);
    private static final ProtectionVerdict DENY = ProtectionVerdict.denied(ID, null);

    private final IslandProtection gate;
    private final IntSupplier defaultMembers;

    SkyProtectionProvider(IslandProtection gate, IntSupplier defaultMembers) {
        this.gate = gate;
        this.defaultMembers = defaultMembers;
    }

    @Override public String id() { return ID; }
    @Override public int priority() { return 50; }

    @Override
    public TeamRelation relation(Entity first, Entity second) {
        if (!(first instanceof Player a) || !(second instanceof Player b)) return TeamRelation.NEUTRAL;
        Island island = gate.sky.member(a.getUniqueId());
        return island != null && island.sameIsland(gate.sky.member(b.getUniqueId()))
                ? TeamRelation.SAME_TEAM : TeamRelation.NEUTRAL;
    }

    @Override
    public int quotaCap(RegionIdentity region, String key) {
        if (!"island".equals(region.scope()) || !"members".equals(key)) return -1;
        return defaultMembers.getAsInt();
    }

    @Override
    public @Nullable RegionIdentity resolveRegion(World world, int x, int y, int z) {
        if (!gate.worlds.managed(world)) return null;
        var entry = gate.active(x, z);
        return entry == null ? null : entry.island().region();
    }

    @Override
    public @Nullable ProtectionVerdict evaluate(
            @Nullable Player onlinePlayer, UUID player, World world, int x, int y, int z, ProtectionAction action, boolean explain
    ) {
        var dim = gate.worlds.find(world);
        if (dim == null) return null;
        var entry = gate.entry(x, z);
        if (entry == null && gate.outside(onlinePlayer, dim, x, z, outsideKey(action))) return ALLOW;
        if (entry == null || entry.frozen()) return deny(explain, onlinePlayer, player, entry, null);
        if (action == ProtectionAction.DAMAGE_PLAYER) {
            var policy = entry.access().policy(dim.index());
            if (gate.allowsPvp(onlinePlayer, player, entry, dim, policy)) return ALLOW;
            return deny(explain, onlinePlayer, player, entry, policy.classifier().fixed(Key.PVP).primary());
        }
        var denied = denied(onlinePlayer, player, entry, dim, x, y, z, action);
        return denied == null ? ALLOW : deny(explain, onlinePlayer, player, entry, denied);
    }

    private static Key outsideKey(ProtectionAction action) {
        return switch (action) {
            case BREAK, CUSTOM_BLOCK_BREAK, FURNITURE_BREAK -> Key.BREAK;
            case PLACE, CUSTOM_BLOCK_PLACE, FURNITURE_PLACE, CREATE_SHOP -> Key.PLACE;
            case DAMAGE_PLAYER -> Key.PVP;
            case DAMAGE_ENTITY -> Key.ENTITY_BREAK;
            case OPEN_CONTAINER -> Key.CONTAINER;
            case TRADE_SHOP -> Key.TRADE;
            default -> Key.INTERACT;
        };
    }

    private @Nullable Flag denied(@Nullable Player online, UUID actor, Entry entry, WorldDirectory.WorldEntry dim,
                                  int x, int y, int z, ProtectionAction action) {
        var policy = entry.access().policy(dim.index());
        var c = policy.classifier();
        var rights = entry.access().permissions(actor);
        if (rights != null && rights.unrestricted(dim.index(), action, c)) {
            if (action == ProtectionAction.BREAK && blockType(dim.world(), x, y, z) == null) return c.fixed(Key.BREAK).primary();
            return null;
        }
        var pair = resolveFlags(c, online, dim.world(), x, y, z, action);
        if (pair == null) return c.fixed(Key.BREAK).primary();
        if (pair.exempt() && rights != null) return null;
        var failure = rights == null ? pair.primary() : rights.denied(dim.index(), pair.primary(), pair.secondary());
        return failure != null && online != null && gate.bypass.test(online) ? null : failure;
    }

    private ProtectionVerdict deny(boolean explain, @Nullable Player viewer, UUID player,
                                   @Nullable Entry entry, @Nullable Flag flag) {
        return explain ? ProtectionVerdict.denied(ID, gate.denial(player, viewer, entry, flag)) : DENY;
    }

    private @Nullable Match resolveFlags(ActionTargetClassifier c, @Nullable Player onlinePlayer, World world,
                                         int x, int y, int z, ProtectionAction action) {
        return switch (action) {
            case BREAK, INTERACT -> resolveBlock(c, world, x, y, z, action == ProtectionAction.BREAK);
            case PLACE -> c.defaults(ActionSlot.PLACE);
            case OPEN_CONTAINER -> c.classifyContainerMaterial(c.blockContainerRules() ? blockType(world, x, y, z) : null);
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
        if (onlinePlayer == null || !gate.plugin.scheduler().isOnEntityThread(onlinePlayer)) return null;
        var inv = onlinePlayer.getInventory();
        String main = gate.items.identify(inv.getItemInMainHand());
        return main != null ? main : gate.items.identify(inv.getItemInOffHand());
    }

    private @Nullable String identifyCustom(World world, int x, int y, int z) {
        return blockType(world, x, y, z) == null ? null : gate.blocks.identify(world.getBlockAt(x, y, z));
    }

    private @Nullable Material blockType(World world, int x, int y, int z) {
        if (y < world.getMinHeight() || y >= world.getMaxHeight()
                || !gate.plugin.scheduler().isOnBlockThread(world, x, z)) {
            return null;
        }
        return SpatialProbe.blockTypeIfLoaded(world, x, y, z);
    }
}
