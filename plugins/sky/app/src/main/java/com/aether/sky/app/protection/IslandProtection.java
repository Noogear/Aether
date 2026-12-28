package com.aether.sky.app.protection;

import com.aether.sky.app.config.IslandEffects.Cue;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.config.SkyConfig;
import java.util.concurrent.atomic.LongAdder;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.cooldown.SessionCooldown;
import com.aether.gameplay.protection.CombatProtectionService;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.sky.app.i18n.SkyLabels;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.ActionTargetClassifier.Match;
import com.aether.sky.app.permission.CompiledPermissions;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.app.permission.IslandPolicy;
import com.aether.sky.app.repository.IslandRepository;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import com.aether.sky.app.world.WorldDirectory;
import net.kyori.adventure.text.Component;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Binds protection providers and listeners to a shared island decision path. */
public final class IslandProtection {
    private static final net.kyori.adventure.key.Key DENY_HUD = net.kyori.adventure.key.Key.key("aethersky", "protection_deny");

    final AetherPlugin plugin;
    final SkyService sky;
    final WorldDirectory worlds;
    final IslandPermissions flags;
    final Predicate<Player> bypass;
    private final Supplier<IslandRepository> repository;
    private final SkyLabels labels;
    private final SessionRegistry sessions;
    private final SessionKey<SessionCooldown> denial;
    private Supplier<SkyConfig> config;
    private Predicate<Player> tracing;
    private final HudArbitrator hud;
    final BlockRegistry blocks;
    final ItemRegistry items;

    public IslandProtection(AetherPlugin plugin, SkyService sky, WorldDirectory worlds, IslandPermissions flags,
                   Supplier<IslandRepository> repository, SkyLabels labels, Predicate<Player> bypass, ResourceScope scope) {
        this.plugin = plugin;
        this.sky = sky;
        this.worlds = worlds;
        this.flags = flags;
        this.repository = repository;
        this.labels = labels;
        this.bypass = bypass;
        sessions = plugin.get(SessionRegistry.class);
        denial = sessions.keys().register("sky:deny", _ -> new SessionCooldown(), null, false, scope);
        hud = plugin.get(HudArbitrator.class);
        blocks = plugin.get(BlockRegistry.class);
        items = plugin.get(ItemRegistry.class);
    }

    public void install(ResourceScope scope, Supplier<SkyConfig> config, Predicate<Entity> restoring,
                        Predicate<Block> boundSign, Predicate<Player> tracing) {
        this.config = config;
        this.tracing = tracing;
        plugin.registerListener(new BlockInteractionListener(this, boundSign));
        plugin.registerListener(new EntityInteractionListener(this));
        plugin.registerListener(new ContainerListener(this));
        plugin.registerListener(new WorldProtectionListener(this, restoring));
        plugin.registerListener(new CombatListener(this));
        plugin.registerListener(new BoundaryListener(this));
        if (config.get().crossIslandHoppers()) plugin.registerListener(new HopperProtectionListener(this));
        var provider = new SkyProtectionProvider(this, () -> config.get().limits().defaultMembers());
        scope.own(plugin.get(ProtectionService.class).registerProvider(provider));
        scope.own(plugin.get(CombatProtectionService.class).registerTeamProvider(provider));
        scope.own(plugin.get(RegionQuotaService.class).registerProvider(provider));
    }

    static @Nullable Player responsiblePlayer(@Nullable Entity entity) {
        if (entity instanceof Player p) return p;
        if (entity instanceof org.bukkit.entity.TNTPrimed tnt && tnt.getSource() instanceof Player p) return p;
        if (entity instanceof Projectile shot && shot.getShooter() instanceof Player p) return p;
        if (entity instanceof Tameable pet && pet.getOwner() instanceof Player p) return p;
        if (entity instanceof AreaEffectCloud cloud && cloud.getSource() instanceof Player p) return p;
        return null;
    }

    @Nullable Entry entry(int x, int z) {
        return sky.ready() ? repository.get().directory.atEntry(x, z) : null;
    }

    public @Nullable Entry active(int x, int z) {
        var e = entry(x, z);
        return e == null || e.frozen() ? null : e;
    }

    private final LongAdder denials = new LongAdder();
    public long denials() { return denials.sum(); }

    boolean outside(@Nullable Player actor, WorldEntry dim, int x, int z, Key key) {
        if (!sky.ready()) return false;
        if (actor != null && bypass.test(actor)) return true;
        var settings = config.get().worlds();
        if (settings.spawn().contains(dim.key(), x, z)) return false;
        var policy = settings.outside();
        return key == Key.INTERACT && policy.interact() || policy.defaults().contains(key);
    }

    public boolean allow(Player player, World world, int x, int z, Key action) {
        var dim = worlds.find(world);
        if (dim == null) return true;
        var entry = entry(x, z);
        if (entry == null) return outside(player, dim, x, z, action) || deny(player, null, null);
        var policy = entry.access().policy(dim.index());
        return allow(player, dim, entry, policy.classifier().fixed(action), true);
    }

    boolean allow(Player player, WorldEntry dim, @Nullable Entry entry, Match match, boolean notify) {
        var rights = entry == null ? null : entry.access().permissions(player.getUniqueId());
        return check(player, dim, entry, rights, match, notify);
    }

    boolean check(Player player, WorldEntry dim, @Nullable Entry entry, @Nullable CompiledPermissions rights,
                  Match match, boolean notify) {
        if (entry == null || entry.frozen()) return notify && deny(player, entry, null);
        if (match.exempt() && rights != null) return true;
        if (match.rule() != null && !entry.access().rule(dim.index(), match.rule().id())) return false;
        Flag denied = rights == null ? match.primary() : rights.denied(dim.index(), match.primary(), match.secondary());
        if (denied == null || bypass.test(player)) return true;
        return notify && deny(player, entry, denied);
    }

    boolean pvp(Player actor, Entry entry, WorldEntry dim, IslandPolicy policy) {
        if (allowsPvp(actor, actor.getUniqueId(), entry, dim, policy)) return true;
        return deny(actor, entry, policy.classifier().fixed(Key.PVP).primary());
    }

    boolean allowsPvp(@Nullable Player player, UUID actor, Entry entry, WorldEntry dim, IslandPolicy policy) {
        return policy.rule(Key.PVP).allows(entry.access(), dim.index())
                && (entry.access().mayEnter(dim.index(), actor)
                || player != null && bypass.test(player));
    }

    boolean deny(Player player, @Nullable Entry entry, @Nullable Flag flag) {
        var session = sessions.findOnline(player);
        denials.increment();
        if (session != null && tracing.test(player)) {
            plugin.scheduler().runOnEntity(player, () -> {
                if (sessions.findOnline(player) != session) return;
                player.sendMessage(sky.message("why-trace", flag == null ? "-" : flag.key(),
                        entry == null ? "-" : entry.id(), player.getWorld().getName(),
                        org.bukkit.util.NumberConversions.floor(player.getX()), org.bukkit.util.NumberConversions.floor(player.getZ())));
            }, null);
        }
        int millis = config.get().feedback().denyCooldown();
        if (session != null && (millis == 0 || session.getOrCreate(denial).tryAcquire(TimeUnit.MILLISECONDS.toNanos(millis)))) {
            UUID id = session.playerId();
            config.get().effects().play(plugin, player, Cue.DENY);
            hud.setActionBar(session, DENY_HUD, 60, denial(id, player, entry, flag), 1500L);
        }
        return false;
    }

    Component denial(UUID actor, @Nullable Player viewer, @Nullable Entry entry, @Nullable Flag flag) {
        if (entry == null) return sky.message("protection", sky.message("outside"), sky.message("inside"));
        if (entry.frozen()) return sky.message("access.frozen");
        String template = labels.templateName(viewer, entry.access().name(actor));
        String key = java.util.Objects.requireNonNull(flag).key();
        return sky.message("protection", template, sky.message("permission", labels.flagLabel(viewer, key)));
    }
}
