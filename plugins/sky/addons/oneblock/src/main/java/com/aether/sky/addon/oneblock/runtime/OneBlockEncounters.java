package com.aether.sky.addon.oneblock.runtime;

import com.aether.sky.addon.oneblock.OneBlockPlugin;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.addon.oneblock.storage.OneBlockProgressStore;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.SpatialProbe;
import com.aether.engine.text.MessageBundle;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyService;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.persistence.PersistentDataType;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.function.Supplier;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** Owner-bound encounters. Paid trials retain their wave on logout, despawn and environmental kills. */
public final class OneBlockEncounters {
    private static final NamespacedKey OWNER = new NamespacedKey("oneblock", "owner");
    private static final NamespacedKey TRIAL = new NamespacedKey("oneblock", "trial");
    private static final int[] DX = {1, -1, 0, 0, 1, -1, -1, 1, 0};
    private static final int[] DZ = {0, 0, 1, -1, 1, -1, 1, -1, 0};
    private final OneBlockPlugin plugin;
    private final SkyService sky;
    private final MessageBundle messages;
    private final Supplier<@Nullable OneBlockProgressStore> database;

    public OneBlockEncounters(OneBlockPlugin plugin, SkyService sky, MessageBundle messages,
                       Supplier<@Nullable OneBlockProgressStore> database) {
        this.plugin = plugin;
        this.sky = sky;
        this.messages = messages;
        this.database = database;
    }

    public Listener listener() {
        return new EncounterListener();
    }

    public static @Nullable Location safe(World world, int x, int y, int z) {
        for (int i = 0; i < DX.length; i++) {
            int bx = x + DX[i];
            int bz = z + DZ[i];
            if (!SpatialProbe.isFullCubeOccluding(world, bx, y, bz)) continue;
            if (clear(world, bx, y + 1, bz) && clear(world, bx, y + 2, bz) && clear(world, bx, y + 3, bz)) {
                return new Location(world, bx + .5, y + 1.02, bz + .5);
            }
        }
        return null;
    }

    private static boolean clear(World world, int x, int y, int z) {
        return SpatialProbe.probePassability(world, x, y, z) == SpatialProbe.BlockPassability.PASSABLE;
    }

    public static void spawn(World world, Location loc, EntityType type, UUID owner) {
        world.spawnEntity(loc, type, CreatureSpawnEvent.SpawnReason.CUSTOM, mob ->
                mob.getPersistentDataContainer().set(OWNER, PersistentDataType.STRING, owner.toString()));
    }

    public boolean resume(Player player, Island island, OneBlockRun run) {
        OneBlockGame j = run.game;
        if (j.get(BOSS) == 0 || j.account.busy || run.retired || !near(player, island, run.game, run.game.expedition.world())) return false;
        if (run.guardian != null && run.guardian.isValid()) return false;
        var area = island.area();
        World world = player.getWorld();
        Location loc = safe(world, area.anchorX(), area.baseY(), area.anchorZ());
        if (loc == null) return false;
        return summon(player, island, run, world, loc);
    }

    private static void setHealth(Entity mob, double base) {
        if (!(mob instanceof Mob monster)) throw new IllegalStateException("Invalid wave entity " + mob.getType());
        var health = java.util.Objects.requireNonNull(monster.getAttribute(Attribute.MAX_HEALTH), "Wave requires max health");
        health.setBaseValue(base);
        monster.setHealth(health.getValue());
    }

    private boolean summon(Player player, Island island, OneBlockRun run, World world, Location loc) {
        OneBlockGame j = run.game;
        var wave = java.util.Objects.requireNonNull(j.expedition).waves()[j.n(WAVE) - 1];
        EntityType enemy = wave.enemy();
        Entity entity = world.spawnEntity(loc, enemy, CreatureSpawnEvent.SpawnReason.CUSTOM, mob -> {
            var tags = mob.getPersistentDataContainer();
            tags.set(OWNER, PersistentDataType.STRING, j.player.toString());
            tags.set(TRIAL, PersistentDataType.STRING, island.id().toString());
            mob.setPersistent(false);
            setHealth(mob, wave.hp().eval(j.frame));
        });
        if (!entity.isValid()) return false;
        run.clearGuardian();
        run.guardian = entity;
        Entity[] group = new Entity[wave.adds()];
        attach(run, world, loc, entity, group, enemy);
        player.sendMessage(messages.render("oneblock.wave", j.get(WAVE), j.waves()));
        return true;
    }

    private void attach(OneBlockRun run, World world, Location loc, Entity entity, Entity[] group, EntityType enemy) {
        run.helpers = group;
        run.removeGuardian = () -> {
            plugin.scheduler().runOnEntity(entity, entity::remove, null);
            for (Entity helper : group) if (helper != null) plugin.scheduler().runOnEntity(helper, helper::remove, null);
        };
        for (int i = 0; i < group.length; i++) group[i] = escort(world, loc, enemy, run.game);
    }

    public boolean near(Player player, Island island, OneBlockGame j, Role target) {
        int range = j.rules.services.range;
        Location loc = player.getLocation();
        return sky.dimension(loc.getWorld()) != null && OneBlockEngine.role(sky, loc.getWorld()) == target
                && Math.abs(loc.getX() - island.area().anchorX()) <= range
                && Math.abs(loc.getZ() - island.area().anchorZ()) <= range
                && Math.abs(loc.getY() - island.area().baseY()) <= range;
    }

    private static Entity escort(World world, Location loc, EntityType type, OneBlockGame j) {
        return world.spawnEntity(loc, type, CreatureSpawnEvent.SpawnReason.CUSTOM, mob -> {
            var tags = mob.getPersistentDataContainer();
            tags.set(OWNER, PersistentDataType.STRING, j.player.toString());
            tags.set(TRIAL, PersistentDataType.STRING, j.island.toString());
            mob.setPersistent(false);
        });
    }

    private static @Nullable String owner(Entity entity) {
        return entity.getPersistentDataContainer().get(OWNER, PersistentDataType.STRING);
    }

    private @Nullable OneBlockRun trial(Entity mob, String owner) {
        String id = mob.getPersistentDataContainer().get(TRIAL, PersistentDataType.STRING);
        OneBlockProgressStore store = database.get();
        if (id == null || store == null) return null;
        return store.find(UUID.fromString(id), UUID.fromString(owner));
    }

    private boolean allowed(Entity mob, Player player) {
        String owner = owner(mob);
        if (owner == null) return true;
        if (!mob.getPersistentDataContainer().has(TRIAL)) return owner.equals(player.getUniqueId().toString());
        OneBlockRun run = trial(mob, owner);
        if (run == null || !run.owns(mob) || !sky.members(run.game.island).contains(player.getUniqueId())) return false;
        if (player.getUniqueId().equals(run.game.player)) return true;
        OneBlockProgressStore store = database.get();
        if (store == null || !run.game.on(OneBlockServices.Kind.ASSIST)) return false;
        OneBlockRun helper = store.find(run.game.island, player.getUniqueId());
        return helper != null && helper.assisting && run.admit(player.getUniqueId());
    }

    private void handleTarget(EntityTargetLivingEntityEvent event) {
        if (event.getTarget() instanceof Player player && !allowed(event.getEntity(), player)) event.setCancelled(true);
    }

    private void handleDamage(EntityDamageByEntityEvent event) {
        Entity source = event.getDamageSource().getCausingEntity();
        Entity target = event.getEntity();
        if (source instanceof Player player && !(target instanceof Player) && !allowed(target, player)) event.setCancelled(true);
        if (target instanceof Player player && source != null && !(source instanceof Player) && !allowed(source, player)) {
            event.setCancelled(true);
        }
    }

    private void handleExplode(EntityExplodeEvent event) {
        if (owner(event.getEntity()) != null) event.blockList().clear();
    }

    private void handleDeath(EntityDeathEvent event) {
        Entity mob = event.getEntity();
        if (!mob.getPersistentDataContainer().has(TRIAL)) return;
        event.getDrops().clear();
        event.setDroppedExp(0);
        String owner = owner(mob);
        OneBlockProgressStore store = database.get();
        if (owner == null || store == null) return;
        OneBlockRun run = trial(mob, owner);
        if (run == null || run.guardian != mob || !(event.getDamageSource().getCausingEntity() instanceof Player killer)
                || !allowed(mob, killer)) return;
        complete(run, store);
    }

    private final class EncounterListener implements Listener {
        @EventHandler(ignoreCancelled = true)
        public void onTarget(EntityTargetLivingEntityEvent event) { handleTarget(event); }

        @EventHandler(ignoreCancelled = true)
        public void onDamage(EntityDamageByEntityEvent event) { handleDamage(event); }

        @EventHandler(ignoreCancelled = true)
        public void onExplode(EntityExplodeEvent event) { handleExplode(event); }

        @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
        public void onDeath(EntityDeathEvent event) { handleDeath(event); }
    }

    private void complete(OneBlockRun run, OneBlockProgressStore store) {
        Island island = sky.island(run.game.island);
        Player player = plugin.get(SessionRegistry.class).onlinePlayer(run.game.player);
        if (island == null || player == null || !Bukkit.isOwnedByCurrentRegion(player) || !near(player, island, run.game, run.game.expedition.world())) return;
        run.clearGuardian();
        Choice win = new Choice(Action.WAVE, run.game.n(WAVE), 0, run.game.expedition.world());
        sky.exclusive(island, run.game.player, "", () -> plugin.scheduler().supplyOnEntity(player,
                () -> store.decide(run, win)).thenCompose(stage -> stage)).whenComplete((ok, error) -> {
            if (error != null) plugin.getSLF4JLogger().error("Failed to settle trial wave", error);
            else if (ok) plugin.scheduler().runOnEntity(player, () -> {
                if (run.game.get(BOSS) == 0) messages.send(player, "oneblock.cleared");
                else if (!resume(player, island, run)) messages.send(player, "oneblock.resume");
            }, null);
        });
    }
}
