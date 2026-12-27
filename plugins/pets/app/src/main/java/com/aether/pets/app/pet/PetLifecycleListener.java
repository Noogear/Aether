package com.aether.pets.app.pet;

import com.aether.engine.runtime.KeyedCoalescer.Refresh;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetEvents;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.appearance.PetTemplateLoader.AppearanceKind;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import org.bukkit.Bukkit;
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
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerRespawnEvent.RespawnReason;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Package-private Bukkit event adapter translating owner combat, swim, and glide
 * events onto {@link PetManagerImpl}. Join, quit, and world-switch flow through {@code SessionRegistry}.
 */
final class PetLifecycleListener implements Listener {

    private final PetManagerImpl manager;

    PetLifecycleListener(PetManagerImpl manager) {
        this.manager = manager;
    }

    void handleWorldChange(Player p) {
        var state = manager.findSessionState(p);
        if (state == null) return;
        manager.previewController().clearPreview(p.getUniqueId());
        var reason = state.onWorldSwitch();
        if (reason != null) {
            if (reason == RespawnReason.END_PORTAL) restoreAfterRespawn(p);
            return;
        }
        PetUserData data = manager.userStore().getOnline(p.getUniqueId());
        if (data != null) {
            manager.spawnForPlayerIfAllowed(p, data);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        if (manager.configHandle().get().core().settings().despawnOnDeath()) {
            manager.despawnPet(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        var state = manager.findSessionState(event.getPlayer());
        if (state != null) state.respawn.set(event.getRespawnReason());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPostRespawn(PlayerPostRespawnEvent event) {
        var player = event.getPlayer();
        var state = manager.findSessionState(player);
        if (state != null && state.respawn.compareAndSet(event.getRespawnReason(), null)) restoreAfterRespawn(player);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent event) {
        var state = manager.findSessionState(event.getPlayer());
        if (state != null) state.onTeleport(event);
    }

    private void restoreAfterRespawn(Player p) {
        if (manager.closed() || !p.isOnline()) return;
        PetUserData data = manager.userStore().getOnline(p.getUniqueId());
        if (data == null || !data.enabled()) {
            return;
        }
        List<PetDefinition> unlocked = data.randomOnRespawn() ? manager.unlockedDefinitions(p) : List.of();
        if (unlocked.isEmpty()) {
            manager.spawnForPlayerIfAllowed(p, data);
            return;
        }
        String picked = PetSceneFactory.pickRandomPetId(unlocked, data.selectedPetId());
        summon(p, data, picked, true);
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
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGlide(EntityToggleGlideEvent event) {
        if (event.getEntity() instanceof Player p) {
            boolean glide = event.isGliding();
            manager.withLive(p.getUniqueId(), pet -> pet.updateOwnerMotionFlags(glide));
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
            var pet = manager.livePet(victim.getUniqueId());
            if (pet != null) pet.triggerHurtImpulse(event.getFinalDamage());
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
        var state = manager.findSessionState(player);
        if (state == null) return;
        state.combat.set(TimeUnit.SECONDS.toNanos(seconds));
        var active = state.activePet.get();
        if (active != null) active.hideForCombat();
    }

    boolean summon(Player player, PetUserData data, @Nullable String id, boolean automatic) {
        UUID uid = player.getUniqueId();
        var target = manager.catalog().find(Objects.requireNonNullElse(id, data.selectedPetId()));
        if (target == null || automatic && !data.enabled() || !allowed(player, target.definition())) {
            if (automatic) manager.despawnPet(uid);
            return false;
        }
        var current = manager.livePet(uid);
        if (!authorize(player, data, current, target, id != null)) return false;
        boolean select = !automatic || id != null;
        PetUserData next = select ? data.withSelectedPet(target.definition().id()) : data;
        var pet = manager.spawnPetNow(player, target, next);
        if (pet == null) return false;
        if (PetEvents.Spawn.getHandlerList().getRegisteredListeners().length > 0) {
            new PetEvents.Spawn(player, pet).callEvent();
        }
        if (select) manager.publishRefresh(uid);
        return true;
    }

    private static boolean switchAllowed(Player owner, @Nullable ActivePetImpl previous, CompiledPetTemplate target) {
        return PetEvents.Switch.getHandlerList().getRegisteredListeners().length == 0
                || new PetEvents.Switch(owner, previous == null ? null : previous.definition(), target.definition()).callEvent();
    }

    private boolean authorize(Player player, PetUserData data, @Nullable ActivePetImpl current,
                              CompiledPetTemplate target, boolean switching) {
        if (switching && !switchAllowed(player, current, target)) return false;
        UUID uid = data.uuid();
        return (PetEvents.PreSpawn.getHandlerList().getRegisteredListeners().length == 0
                || new PetEvents.PreSpawn(player, target.definition()).callEvent()) && !manager.closed()
                && data == manager.userStore().getOnline(uid) && current == manager.livePet(uid)
                && target == manager.catalog().find(target.definition().id()) && allowed(player, target.definition());
    }

    private boolean allowed(Player player, PetDefinition def) {
        return player.isOnline() && !player.isDead() && player.hasPermission("aetherpets.use")
                && manager.configHandle().get().core().settings().worldFilter().isWorldAllowed(player.getWorld().getName())
                && (def.permission().isEmpty() || player.hasPermission(def.permission()));
    }

    void handleJoin(Player player) {
        manager.visibilityPolicy().updateGameMode(player.getUniqueId(), player.getGameMode());
        UUID uid = player.getUniqueId();
        if (manager.userStore().getOnline(uid) != null) {
            finishJoin(player, uid);
            return;
        }
        manager.userStore().attachAsync(uid, player.getName()).whenComplete((loaded, failure) -> {
            if (failure != null) manager.plugin().getSLF4JLogger().error("Pet login failed for {}", uid, failure);
            else manager.plugin().scheduler().runOnEntity(player, () -> finishJoin(player, uid), null);
        });
    }

    private void finishJoin(Player player, UUID uid) {
        PetUserData data = manager.userStore().getOnline(uid);
        if (manager.closed() || !player.isOnline() || Bukkit.getPlayer(uid) != player || data == null) return;
        if (!player.getName().equals(data.username())) {
            data = manager.userStore().mutateLoaded(uid, cur -> cur.withUsername(player.getName()));
        }
        manager.visibilityPolicy().setHideOthers(uid, data.hideOthers());
        if (!data.hideOthers()) manager.refreshViewer(uid);
        manager.spawnForPlayerIfAllowed(player, data);
    }

    void notifyDespawn(ActivePetImpl pet) {
        if (PetEvents.Despawn.getHandlerList().getRegisteredListeners().length == 0) return;
        var owner = Bukkit.getPlayer(pet.ownerUuid());
        var scheduler = manager.plugin().scheduler();
        Runnable notify = () -> new PetEvents.Despawn(pet).callEvent();
        Runnable fallback = () -> scheduler.runGlobal(notify);
        if (owner == null || !owner.isOnline()) fallback.run();
        else scheduler.runOnEntity(owner, notify, fallback);
    }

    void refreshOnline(com.aether.engine.session.AetherSession[] online) {
        for (var session : online) {
            var id = session.playerId();
            var player = session.bukkitPlayer();
            if (player == null) continue;
            var data = manager.userStore().getOnline(id);
            if ((data == null || !data.enabled()) && manager.livePet(id) == null) continue;
            try {
                manager.plugin().scheduler().runOnEntity(player, () -> refresh(player), null);
            } catch (RuntimeException failure) {
                manager.plugin().getSLF4JLogger().error("Pet refresh failed for {}", id, failure);
            }
        }
    }

    private void refresh(Player player) {
        if (manager.closed() || !player.isOnline()) return;
        var data = manager.userStore().getOnline(player.getUniqueId());
        if (data != null) {
            manager.spawnForPlayerIfAllowed(player, data);
        }
    }

    private final Refresh refreshing = new Refresh();

    void itemsChanged() {
        refreshing.submit(task -> manager.plugin().scheduler().runGlobalDelayed(1, task), this::refreshItems);
    }

    private void refreshItems() {
        if (manager.closed()) return;
        try {
            manager.actionCoordinator().prepareItems(manager.items());
        } catch (RuntimeException ex) {
            manager.plugin().getSLF4JLogger().warn("Keeping previous action items", ex);
        }
        manager.refreshBus().publish(PetManagerImpl.ITEM_REFRESH);
        for (var pet : manager.liveInstances()) {
            if (!usesCustomItem(pet.templateRef())) continue;
            String id = pet.definition().id();
            var player = Bukkit.getPlayer(pet.ownerUuid());
            if (player == null) continue;
            manager.plugin().scheduler().runOnEntity(player, () -> {
                if (pet == manager.livePet(pet.ownerUuid())) manager.refreshModel(player, id);
            }, null);
        }
    }

    private static boolean usesCustomItem(CompiledPetTemplate template) {
        if (template.kind() == AppearanceKind.ITEM_DISPLAY
                && template.menuItem() != null && template.menuItem().customItemId() != null) return true;
        for (var spec : template.templateEquipment().values()) if (spec.customItemId() != null) return true;
        return false;
    }

    void permissionsChanged(UUID id) {
        var player = Bukkit.getPlayer(id);
        PetSessionState st = manager.findSessionState(id);
        if (player == null || st == null || manager.closed()) return;
        st.checkingPermissions.submit((run, retired) -> manager.plugin().scheduler().runOnEntity(player, run, retired),
            () -> reconcilePermissionsOnEntity(player, id));
    }

    private void reconcilePermissionsOnEntity(Player player, UUID id) {
        if (manager.closed() || !player.isOnline()) return;
        var data = manager.userStore().getOnline(id);
        var pet = manager.livePet(id);
        if (data != null && needsPermissionRespawn(player, pet)) {
            manager.spawnForPlayerIfAllowed(player, data);
        }
        manager.publishRefresh(id);
    }

    private boolean needsPermissionRespawn(Player player, @Nullable ActivePetImpl pet) {
        return pet == null || !allowed(player, pet.definition()) || pet.needsColorRefresh(player);
    }
}
