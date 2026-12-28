package com.aether.sky.app.protection;

import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.permission.IslandPolicy;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import org.bukkit.entity.Entity;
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
        boolean incidental = !blast && !(target instanceof Player);
        if (incidental && !(e instanceof EntityDamageByEntityEvent)) return;
        var dim = gate.worlds.find(target.getWorld());
        if (dim == null) return;
        Player actor = attackerOf(e, target);
        if (incidental && actor == null) return;
        var entry = gate.entry(NumberConversions.floor(target.getX()), NumberConversions.floor(target.getZ()));
        if (entry == null || entry.frozen()) {
            if (blast) e.setCancelled(true);
            else if (actor != null) {
                e.setCancelled(true);
                gate.deny(actor, entry, null);
            }
            return;
        }
        if (!damageAllowed(e.getCause(), actor, target, entry, dim)) e.setCancelled(true);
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
        var entry = gate.entry(NumberConversions.floor(target.getX()), NumberConversions.floor(target.getZ()));
        if (entry == null || entry.frozen()) {
            gate.deny(actor, entry, null);
            return true;
        }
        return !damageAllowed(EntityDamageEvent.DamageCause.MAGIC, actor, target, entry, dim);
    }

    private static boolean protectedVisitor(Player p, Entry entry, WorldEntry dim, IslandPolicy policy, Key rule) {
        return policy.rule(rule).allows(entry.access(), dim.index()) && entry.access().visitor(p.getUniqueId());
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent e) {
        Player p = e.getPlayer();
        var dim = gate.worlds.find(p.getWorld());
        if (dim == null) return;
        var entry = gate.active(NumberConversions.floor(p.getX()), NumberConversions.floor(p.getZ()));
        if (entry == null) return;
        if (!protectedVisitor(p, entry, dim, entry.access().policy(dim.index()), Key.VISITOR_KEEP)) return;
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
        var entry = gate.active(NumberConversions.floor(player.getX()), NumberConversions.floor(player.getZ()));
        if (entry != null && !entry.access().policy(dim.index()).rule(Key.HUNGER_LOSS).allows(entry.access(), dim.index())) {
            e.setCancelled(true);
        }
    }
}
