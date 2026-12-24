package com.aether.pets.app.pet;

import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetEvents;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.appearance.PetTemplateLoader.AppearanceKind;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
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
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Package-private Bukkit event adapter translating owner lifecycle, combat, swim, and glide
 * events onto {@link PetManagerImpl} without exposing {@code Listener} in public APIs.
 */
final class PetLifecycleListener implements Listener {

    private final PetManagerImpl manager;
    private final ConcurrentHashMap<UUID, Object> combatChecks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Player> respawning = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Player> checkingPermissions = new ConcurrentHashMap<>();

    PetLifecycleListener(PetManagerImpl manager) {
        this.manager = manager;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        handleJoin(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        handleQuit(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player p = event.getPlayer();
        manager.previewController().clearPreview(p.getUniqueId());
        if (respawning.get(p.getUniqueId()) == p) return;
        PetUserData data = manager.userStore().getOnline(p.getUniqueId());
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
        UUID id = p.getUniqueId();
        if (respawning.put(id, p) == p) return;
        manager.plugin().scheduler().deferOnEntity(p, () -> {
            if (respawning.remove(id, p) && !manager.closed()) restoreAfterRespawn(p);
        }, () -> respawning.remove(id, p));
    }

    private void restoreAfterRespawn(Player p) {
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
        manager.switchPet(p, picked);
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

    @EventHandler(priority = EventPriority.MONITOR)
    public void poseChanged(org.bukkit.event.entity.EntityPoseChangeEvent event) {
        if (event.getEntity() instanceof Player player) dimensionsChanged(player);
    }

    void dimensionsChanged(Player player) {
        var pet = manager.livePet(player.getUniqueId());
        if (pet != null) pet.updateDimensions(player);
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
        UUID uid = player.getUniqueId();
        manager.visibilityPolicy().markCombatHidden(uid, seconds);
        if (combatChecks.containsKey(uid)) return;
        Object token = new Object();
        if (combatChecks.putIfAbsent(uid, token) != null) return;
        manager.refreshActiveVisibility(uid);
        checkCombat(token, uid, seconds * 1000L);
    }

    private void checkCombat(Object token, UUID uid, long millis) {
        manager.plugin().scheduler().runAsyncDelayed(millis, () -> {
            if (manager.closed() || combatChecks.get(uid) != token) return;
            long remaining = manager.visibilityPolicy().combatRemaining(uid);
            if (remaining <= 0) {
                if (!combatChecks.remove(uid, token)) return;
                manager.refreshActiveVisibility(uid);
                // A hit can extend the deadline between the first read and removal.
                remaining = manager.visibilityPolicy().combatRemaining(uid);
                if (remaining <= 0 || combatChecks.putIfAbsent(uid, token) != null) return;
            }
            checkCombat(token, uid, 1 + remaining / 1_000_000L);
        });
    }

    boolean summon(Player player, PetUserData data, @Nullable String id, boolean automatic) {
        UUID uid = player.getUniqueId();
        var target = manager.catalog().find(id == null ? data.selectedPetId() : id);
        if (target == null || automatic && !data.enabled() || !allowed(player, target.definition())) {
            if (automatic) manager.despawnPet(uid);
            return false;
        }
        var current = manager.livePet(uid);
        if (id != null && !switchAllowed(player, current, target)) return false;
        if (!authorize(player, data, current, target)) return false;
        PetUserData next = automatic ? data : data.withSelectedPet(target.definition().id());
        manager.spawnPetNow(player, target, next);
        if (!automatic) manager.publishRefresh(uid);
        return true;
    }

    private static boolean switchAllowed(Player owner, @Nullable ActivePetImpl previous, CompiledPetTemplate target) {
        return new PetEvents.Switch(owner, previous == null ? null : previous.definition(), target.definition()).callEvent();
    }

    private boolean authorize(Player player, PetUserData data, @Nullable ActivePetImpl current, CompiledPetTemplate target) {
        UUID uid = data.uuid();
        return new PetEvents.PreSpawn(player, target.definition()).callEvent() && !manager.closed()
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

    void clearState() {
        combatChecks.clear();
        checkingPermissions.clear();
        respawning.clear();
    }

    void handleQuit(UUID uid) {
        manager.previewController().clearPreview(uid);
        combatChecks.remove(uid);
        checkingPermissions.remove(uid);
        respawning.remove(uid);
        manager.visibilityPolicy().forgetPlayer(uid);
        manager.despawnPet(uid);
    }

    void notifyDespawn(ActivePetImpl pet) {
        var owner = Bukkit.getPlayer(pet.ownerUuid());
        var scheduler = manager.plugin().scheduler();
        Runnable notify = () -> new PetEvents.Despawn(pet).callEvent();
        Runnable fallback = () -> scheduler.runGlobal(notify);
        if (owner == null || !owner.isOnline()) fallback.run();
        else scheduler.runOnEntity(owner, notify, fallback);
    }

    void refreshOnline() {
        if (Bukkit.getServer() == null) return;
        for (var player : Bukkit.getOnlinePlayers()) {
            var id = player.getUniqueId();
            var data = manager.userStore().getOnline(id);
            if ((data == null || !data.enabled()) && manager.livePet(id) == null) continue;
            try {
                manager.plugin().scheduler().runOnEntity(player, () -> refresh(player), null);
            } catch (RuntimeException failure) {
                manager.plugin().getSLF4JLogger().error("Pet refresh failed for {}", player.getUniqueId(), failure);
            }
        }
    }

    private void refresh(Player player) {
        if (manager.closed() || !player.isOnline()) return;
        var data = manager.userStore().getOnline(player.getUniqueId());
        if (data != null && !manager.previewController().hasPreview(player.getUniqueId())) {
            manager.spawnForPlayerIfAllowed(player, data);
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean refreshing = new java.util.concurrent.atomic.AtomicBoolean();

    void itemsChanged() {
        if (!refreshing.compareAndSet(false, true)) return;
        try {
            manager.plugin().scheduler().runGlobalDelayed(1, this::refreshItems);
        } catch (RuntimeException failure) {
            refreshing.set(false);
            throw failure;
        }
    }

    private void refreshItems() {
        refreshing.set(false);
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
        if (player == null || manager.closed() || checkingPermissions.put(id, player) == player) return;
        manager.plugin().scheduler().runOnEntity(player, () -> {
            if (!checkingPermissions.remove(id, player) || manager.closed() || !player.isOnline()) return;
            var data = manager.userStore().getOnline(id);
            var pet = manager.livePet(id);
            if (data != null && !manager.previewController().hasPreview(id)
                    && (pet == null || !allowed(player, pet.definition()) || pet.needsColorRefresh(player))) {
                manager.spawnForPlayerIfAllowed(player, data);
            }
            manager.publishRefresh(id);
        }, () -> checkingPermissions.remove(id, player));
    }
}
