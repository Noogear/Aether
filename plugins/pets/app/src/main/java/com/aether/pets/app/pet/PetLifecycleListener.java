package com.aether.pets.app.pet;

import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetUserData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.entity.EntityToggleSwimEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBedLeaveEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

import java.util.List;
import java.util.UUID;

/**
 * Package-private Bukkit event adapter translating owner lifecycle, combat, swim, and glide
 * events onto {@link PetManagerImpl} without exposing {@code Listener} in public APIs.
 */
final class PetLifecycleListener implements Listener {

    private final PetManagerImpl manager;

    PetLifecycleListener(PetManagerImpl manager) {
        this.manager = manager;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        manager.handleJoin(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        manager.handleQuit(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player p = event.getPlayer();
        manager.previewController().clearPreview(p.getUniqueId());
        PetUserData data = manager.userStore().getCached(p.getUniqueId());
        if (data != null) {
            manager.spawnForPlayerIfAllowed(p, data);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        if (manager.configHandle().get().core().settings().despawnOnDeath()) {
            manager.despawnPet(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        Player p = event.getPlayer();
        PetUserData data = manager.userStore().getCached(p.getUniqueId());
        if (data == null || !data.enabled()) {
            return;
        }
        List<PetDefinition> unlocked = data.randomOnRespawn() ? manager.unlockedDefinitions(p) : List.of();
        if (unlocked.isEmpty()) {
            manager.spawnForPlayerIfAllowed(p, data);
            return;
        }
        String picked = PetSceneFactory.pickRandomPetId(unlocked, data.selectedPetId());
        manager.mutatePlayer(p, cur -> cur.withSelectedPet(picked), updated -> manager.spawnForPlayerIfAllowed(p, updated));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameMode(PlayerGameModeChangeEvent event) {
        UUID uid = event.getPlayer().getUniqueId();
        manager.visibilityPolicy().updateGameMode(uid, event.getNewGameMode());
        manager.refreshActiveVisibility(uid);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwim(EntityToggleSwimEvent event) {
        if (event.getEntity() instanceof Player p) {
            boolean swim = event.isSwimming();
            manager.withLive(p.getUniqueId(), pet -> pet.updateOwnerStateFlags(swim, p.isSleeping(), p.isInsideVehicle()));
            if (swim && manager.configHandle().get().runtime().perch().autoUnperchOnSwim()) {
                ActivePetImpl a = manager.livePet(p.getUniqueId());
                if (a != null && a.mode().isPerched()) {
                    manager.setMode(p, PetMode.COMFORT_HOVER);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGlide(EntityToggleGlideEvent event) {
        if (event.getEntity() instanceof Player p) {
            boolean sprint = p.isSprinting();
            boolean glide = event.isGliding();
            manager.withLive(p.getUniqueId(), pet -> pet.updateOwnerMotionFlags(sprint, glide));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBedEnter(PlayerBedEnterEvent event) {
        Player p = event.getPlayer();
        manager.withLive(p.getUniqueId(), pet -> pet.updateOwnerStateFlags(p.isSwimming(), true, p.isInsideVehicle()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBedLeave(PlayerBedLeaveEvent event) {
        Player p = event.getPlayer();
        manager.withLive(p.getUniqueId(), pet -> pet.updateOwnerStateFlags(p.isSwimming(), false, p.isInsideVehicle()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMount(EntityMountEvent event) {
        if (event.getEntity() instanceof Player p) {
            manager.withLive(p.getUniqueId(), pet -> pet.updateOwnerStateFlags(p.isSwimming(), p.isSleeping(), true));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDismount(EntityDismountEvent event) {
        if (event.getEntity() instanceof Player p) {
            manager.withLive(p.getUniqueId(), pet -> pet.updateOwnerStateFlags(p.isSwimming(), p.isSleeping(), false));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHurt(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player victim) {
            double dmg = event.getFinalDamage();
            manager.withLive(victim.getUniqueId(), pet -> pet.triggerHurtImpulse(dmg));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSwing(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action == Action.LEFT_CLICK_AIR || action == Action.LEFT_CLICK_BLOCK) {
            manager.withLive(event.getPlayer().getUniqueId(), pet -> pet.triggerAttackImpulse(true));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        manager.withLive(event.getPlayer().getUniqueId(), ActivePetImpl::triggerConsumeImpulse);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCombat(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player attacker) {
            manager.withLive(attacker.getUniqueId(), pet -> pet.triggerAttackImpulse(false));
        }
        var vis = manager.configHandle().get().core().visibility();
        if (!vis.hideInCombat() || vis.combatHideSeconds() <= 0) {
            return;
        }
        int seconds = vis.combatHideSeconds();
        if (event.getEntity() instanceof Player victim) {
            markCombatHidden(victim, seconds);
        }
        if (event.getDamager() instanceof Player attacker) {
            markCombatHidden(attacker, seconds);
        }
    }

    private void markCombatHidden(Player player, int seconds) {
        UUID uid = player.getUniqueId();
        manager.visibilityPolicy().markCombatHidden(uid, seconds);
        manager.refreshActiveVisibility(uid);
        long delayTicks = Math.max(1L, seconds * 20L + 2L);
        manager.plugin().scheduler().runOnEntityDelayed(player, delayTicks, () -> {
            if (!manager.visibilityPolicy().isCombatHidden(uid)) {
                manager.refreshActiveVisibility(uid);
            }
        }, null);
    }
}
