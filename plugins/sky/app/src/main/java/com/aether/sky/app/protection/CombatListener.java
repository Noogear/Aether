package com.aether.sky.app.protection;

import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.permission.IslandPolicy;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.AreaEffectCloudApplyEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.util.Collection;

final class CombatListener implements Listener {
    private final IslandProtection gate;

    CombatListener(IslandProtection gate) { this.gate = gate; }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityDamage(EntityDamageEvent e) {
        Entity target = e.getEntity();
        boolean blast = isBlast(e.getCause());
        if (target instanceof ArmorStand || target instanceof Hanging) {
            protectDisplay(e, target, blast);
            return;
        }
        boolean incidental = !blast && !(target instanceof Player);
        if (incidental && !(e instanceof EntityDamageByEntityEvent)) return;
        var dim = gate.worlds.find(target.getWorld());
        if (dim == null) return;
        Player actor = attackerOf(e, target);
        if (incidental && actor == null) return;
        if (blast && !localBlast(e, target, dim) || !permitted(e.getCause(), actor, target, dim)) e.setCancelled(true);
    }

    private void protectDisplay(EntityDamageEvent event, Entity target, boolean blast) {
        var direct = event.getDamageSource().getDirectEntity();
        if ((blast || direct != null) && !gate.mayBreak(target, direct, blast, direct != null)) event.setCancelled(true);
    }

    private boolean localBlast(EntityDamageEvent event, Entity target, WorldEntry dim) {
        var source = event.getDamageSource();
        var direct = source.getDirectEntity();
        var origin = direct == null || direct instanceof Player ? source.getDamageLocation() : direct.getOrigin();
        if (origin == null) return direct == null || direct instanceof Player;
        var entry = gate.entry(NumberConversions.floor(target.getX()), NumberConversions.floor(target.getZ()));
        return gate.sameOrigin(dim, entry, origin, Key.EXPLOSION_DAMAGE);
    }

    private static boolean isBlast(EntityDamageEvent.DamageCause cause) {
        return cause == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION
                || cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION;
    }

    private static @Nullable Player attackerOf(EntityDamageEvent e, Entity target) {
        if (!(e instanceof EntityDamageByEntityEvent attack)) return null;
        Player actor = IslandProtection.responsiblePlayer(attack.getDamager());
        return actor == null || actor.equals(target) ? null : actor;
    }

    private boolean permitted(EntityDamageEvent.DamageCause cause, @Nullable Player actor, Entity target, WorldEntry dim) {
        int x = NumberConversions.floor(target.getX()), z = NumberConversions.floor(target.getZ());
        var entry = gate.entry(x, z);
        if (entry == null) return outside(cause, actor, target, dim, x, z);
        if (entry.frozen()) return actor != null && gate.deny(actor, entry, null);
        return damageAllowed(cause, actor, target, entry, dim);
    }

    private boolean outside(EntityDamageEvent.DamageCause cause, @Nullable Player actor, Entity target,
                            WorldEntry dim, int x, int z) {
        if (!gate.sky.ready()) return false;
        if (target instanceof Player && cause == EntityDamageEvent.DamageCause.FALL
                && !gate.outside(null, dim, x, z, Key.FALL_DAMAGE)) return false;
        if (isBlast(cause) && !gate.outside(null, dim, x, z, Key.EXPLOSION_DAMAGE)) return false;
        if (target instanceof Player && gate.outside(null, dim, x, z, Key.VISITOR_SAFE)) return false;
        if (actor == null) return true;
        boolean allowed = target instanceof Player ? gate.outside(actor, dim, x, z, Key.PVP)
                : gate.outside(actor, dim, x, z, gate.flags.policy(dim.index()).classifier().classifyDamageEntity(target));
        return allowed || gate.deny(actor, null, null);
    }

    private boolean damageAllowed(EntityDamageEvent.DamageCause cause, @Nullable Player actor, Entity target, Entry entry, WorldEntry dim) {
        var policy = entry.access().policy(dim.index());
        if (target instanceof Player && cause == EntityDamageEvent.DamageCause.FALL
                && !policy.rule(Key.FALL_DAMAGE).allows(entry.access(), dim.index())) return false;
        if (isBlast(cause) && !policy.rule(Key.EXPLOSION_DAMAGE).allows(entry.access(), dim.index())) return false;
        if (target instanceof Player p && protectedVisitor(p, entry, dim, policy, Key.VISITOR_SAFE)) return false;
        return actor == null || attack(actor, target, entry, dim, policy);
    }

    private boolean attack(Player actor, Entity target, Entry entry, WorldEntry dim, IslandPolicy policy) {
        if (target instanceof Player) return gate.pvp(actor, entry, dim, policy);
        var rights = entry.access().permissions(actor.getUniqueId());
        if (policy.classifier().unrestricted(rights, dim.index(), com.aether.sky.api.ProtectionRuleRegistry.ActionSlot.DAMAGE_ENTITY)) return true;
        return gate.check(actor, dim, entry, rights, policy.classifier().classifyDamageEntity(target), true);
    }

    private boolean blockedEffect(Player actor, Entity target) {
        if (target.equals(actor)) return false;
        var dim = gate.worlds.find(target.getWorld());
        if (dim == null) return false;
        return !permitted(EntityDamageEvent.DamageCause.MAGIC, actor, target, dim);
    }

    private static boolean protectedVisitor(Player p, Entry entry, WorldEntry dim, IslandPolicy policy, Key rule) {
        return policy.rule(rule).allows(entry.access(), dim.index()) && entry.access().visitor(p.getUniqueId());
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent e) {
        Player p = e.getPlayer();
        var dim = gate.worlds.find(p.getWorld());
        if (dim == null) return;
        int x = NumberConversions.floor(p.getX()), z = NumberConversions.floor(p.getZ());
        var entry = gate.entry(x, z);
        if (entry == null ? !gate.outside(null, dim, x, z, Key.VISITOR_KEEP)
                : entry.frozen() || !protectedVisitor(p, entry, dim, entry.access().policy(dim.index()), Key.VISITOR_KEEP)) return;
        e.setKeepInventory(true);
        e.setKeepLevel(true);
        e.getDrops().clear();
        e.setDroppedExp(0);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPotionSplash(PotionSplashEvent e) {
        var potion = e.getPotion();
        if (!gate.worlds.managed(potion.getWorld()) || !(potion.getShooter() instanceof Player actor)) return;
        if (!harmful(potion.getEffects())) return;
        for (org.bukkit.entity.LivingEntity target : e.getAffectedEntities()) {
            if (blockedEffect(actor, target)) e.setIntensity(target, 0);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onAreaEffectCloudApply(AreaEffectCloudApplyEvent e) {
        var cloud = e.getEntity();
        if (!gate.worlds.managed(cloud.getWorld()) || !(cloud.getSource() instanceof Player actor)) return;
        var base = cloud.getBasePotionType();
        if (!harmful(cloud.getCustomEffects()) && (base == null || !harmful(base.getPotionEffects()))) return;
        e.getAffectedEntities().removeIf(entity -> blockedEffect(actor, entity));
    }

    private static boolean harmful(Collection<PotionEffect> effects) {
        for (PotionEffect effect : effects) {
            if (effect.getType().getEffectCategory() == PotionEffectType.Category.HARMFUL) return true;
        }
        return false;
    }

    @EventHandler(ignoreCancelled = true)
    public void onHunger(FoodLevelChangeEvent e) {
        if (!(e.getEntity() instanceof Player player) || e.getFoodLevel() >= player.getFoodLevel()) return;
        var dim = gate.worlds.find(player.getWorld());
        if (dim == null) return;
        if (!gate.ruleAt(dim, NumberConversions.floor(player.getX()), NumberConversions.floor(player.getZ()), Key.HUNGER_LOSS)) {
            e.setCancelled(true);
        }
    }
}
