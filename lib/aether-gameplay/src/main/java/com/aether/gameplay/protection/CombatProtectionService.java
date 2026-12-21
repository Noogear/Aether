package com.aether.gameplay.protection;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.GameRules;
import org.bukkit.World;
import org.bukkit.entity.AnimalTamer;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Pluggable PvP/PvE combat and team-relation arbitrator using Paper 26.3's non-deprecated
 * {@link GameRules#PVP}, projectile/pet ownership resolution, Bukkit scoreboard teams, and
 * fallback delegation to {@link ProtectionService}.
 */
@ThreadSafe
public final class CombatProtectionService implements AutoCloseable {

    public enum TeamRelation {
        SAME_TEAM,
        ALLY,
        NEUTRAL,
        ENEMY
    }

    public interface TeamRelationProvider {
        String id();
        default int priority() { return 0; }
        TeamRelation relation(Entity first, Entity second);
    }

    public interface CombatProvider {
        String id();
        default int priority() { return 0; }
        ProviderDecision canDamage(Entity attacker, Entity victim);
    }

    private static final Comparator<TeamRelationProvider> TEAM_ORDER = Comparator
            .comparingInt(TeamRelationProvider::priority).reversed()
            .thenComparing(TeamRelationProvider::id);

    private static final Comparator<CombatProvider> COMBAT_ORDER = Comparator
            .comparingInt(CombatProvider::priority).reversed()
            .thenComparing(CombatProvider::id);

    private final @Nullable ProtectionService protectionService;
    private final Predicate<World> pvpEnabledChecker;
    private final Object writeLock = new Object();
    private volatile TeamRelationProvider[] teamProviders = new TeamRelationProvider[0];
    private volatile CombatProvider[] combatProviders = new CombatProvider[0];

    public CombatProtectionService(@Nullable ProtectionService protectionService) {
        this(protectionService, CombatProtectionService::isWorldPvpEnabled);
    }

    CombatProtectionService(@Nullable ProtectionService protectionService, Predicate<World> pvpEnabledChecker) {
        this.protectionService = protectionService;
        this.pvpEnabledChecker = Objects.requireNonNull(pvpEnabledChecker, "pvpEnabledChecker");
    }

    public ResourceScope.Registration registerTeamProvider(TeamRelationProvider provider) {
        Objects.requireNonNull(provider, "provider");
        synchronized (writeLock) {
            List<TeamRelationProvider> next = new ArrayList<>(teamProviders.length + 1);
            for (TeamRelationProvider existing : teamProviders) {
                if (!existing.id().equals(provider.id())) next.add(existing);
            }
            next.add(provider);
            next.sort(TEAM_ORDER);
            teamProviders = next.toArray(TeamRelationProvider[]::new);
        }
        return () -> unregisterTeamProvider(provider.id());
    }

    public boolean unregisterTeamProvider(String id) {
        Objects.requireNonNull(id, "id");
        synchronized (writeLock) {
            List<TeamRelationProvider> next = new ArrayList<>(teamProviders.length);
            for (TeamRelationProvider existing : teamProviders) {
                if (!existing.id().equals(id)) next.add(existing);
            }
            boolean removed = next.size() != teamProviders.length;
            if (removed) teamProviders = next.toArray(TeamRelationProvider[]::new);
            return removed;
        }
    }

    public ResourceScope.Registration registerCombatProvider(CombatProvider provider) {
        Objects.requireNonNull(provider, "provider");
        synchronized (writeLock) {
            List<CombatProvider> next = new ArrayList<>(combatProviders.length + 1);
            for (CombatProvider existing : combatProviders) {
                if (!existing.id().equals(provider.id())) next.add(existing);
            }
            next.add(provider);
            next.sort(COMBAT_ORDER);
            combatProviders = next.toArray(CombatProvider[]::new);
        }
        return () -> unregisterCombatProvider(provider.id());
    }

    public boolean unregisterCombatProvider(String id) {
        Objects.requireNonNull(id, "id");
        synchronized (writeLock) {
            List<CombatProvider> next = new ArrayList<>(combatProviders.length);
            for (CombatProvider existing : combatProviders) {
                if (!existing.id().equals(id)) next.add(existing);
            }
            boolean removed = next.size() != combatProviders.length;
            if (removed) combatProviders = next.toArray(CombatProvider[]::new);
            return removed;
        }
    }

    /** Resolves team affiliation between two entities (accounting for projectiles, tamed pets, and scoreboard teams). */
    @HotPath
    public TeamRelation relationBetween(Entity first, Entity second) {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        Entity ownerA = resolveEffectiveOwner(first);
        Entity ownerB = resolveEffectiveOwner(second);
        if (ownerA.equals(ownerB) || sameOwnerUuid(first, second)) {
            return TeamRelation.SAME_TEAM;
        }
        TeamRelationProvider[] snapshot = this.teamProviders;
        for (int i = 0; i < snapshot.length; i++) {
            TeamRelation rel = snapshot[i].relation(ownerA, ownerB);
            if (rel != TeamRelation.NEUTRAL) {
                return rel;
            }
        }
        if (ownerA instanceof Player pA && ownerB instanceof Player pB && isScoreboardFriendly(pA, pB)) {
            return TeamRelation.SAME_TEAM;
        }
        return TeamRelation.NEUTRAL;
    }

    /** Evaluates whether {@code attacker} may deal damage to {@code victim}. */
    @HotPath
    public boolean canDamage(Entity attacker, Entity victim, boolean allowFriendlyFire) {
        Objects.requireNonNull(attacker, "attacker");
        Objects.requireNonNull(victim, "victim");
        Entity effectiveAttacker = resolveEffectiveOwner(attacker);
        if (effectiveAttacker.equals(victim) || isProtectedVictim(victim)) {
            return false;
        }
        if (effectiveAttacker instanceof Player && victim instanceof Player
                && !pvpEnabledChecker.test(victim.getWorld())) {
            return false;
        }
        if (!allowFriendlyFire) {
            TeamRelation rel = relationBetween(effectiveAttacker, victim);
            if (rel == TeamRelation.SAME_TEAM || rel == TeamRelation.ALLY) {
                return false;
            }
        }
        return evaluateProviders(effectiveAttacker, victim);
    }

    @Override
    public void close() {
        synchronized (writeLock) {
            teamProviders = new TeamRelationProvider[0];
            combatProviders = new CombatProvider[0];
        }
    }

    private boolean evaluateProviders(Entity attacker, Entity victim) {
        boolean anyAllow = false;
        CombatProvider[] snapshot = this.combatProviders;
        for (int i = 0; i < snapshot.length; i++) {
            ProviderDecision decision = snapshot[i].canDamage(attacker, victim);
            if (decision == ProviderDecision.DENY) return false;
            if (decision == ProviderDecision.ALLOW) anyAllow = true;
        }
        if (anyAllow) return true;
        if (protectionService != null && attacker instanceof Player player) {
            ProtectionAction action = victim instanceof Player
                    ? ProtectionAction.DAMAGE_PLAYER
                    : ProtectionAction.DAMAGE_ENTITY;
            return protectionService.canPerform(player, victim.getLocation(), action).allowed();
        }
        return true;
    }

    private static boolean isProtectedVictim(Entity victim) {
        if (!victim.isValid() || victim.isDead()) return true;
        if (victim instanceof Player p) {
            GameMode mode = p.getGameMode();
            return mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR;
        }
        return false;
    }

    private static Entity resolveEffectiveOwner(Entity entity) {
        if (entity instanceof Projectile proj) {
            ProjectileSource src = proj.getShooter();
            if (src instanceof Entity shooter) return resolveEffectiveOwner(shooter);
        }
        if (entity instanceof Tameable tame && tame.isTamed()) {
            AnimalTamer owner = tame.getOwner();
            if (owner instanceof Entity ownerEntity) return ownerEntity;
        }
        return entity;
    }

    private static boolean sameOwnerUuid(Entity a, Entity b) {
        UUID idA = ownerUuidOrSelf(a);
        UUID idB = ownerUuidOrSelf(b);
        return idA.equals(idB);
    }

    private static UUID ownerUuidOrSelf(Entity entity) {
        if (entity instanceof Tameable tame && tame.isTamed() && tame.getOwnerUniqueId() != null) {
            return tame.getOwnerUniqueId();
        }
        return entity.getUniqueId();
    }

    private static boolean isWorldPvpEnabled(World world) {
        return Bukkit.getServer() == null || !Boolean.FALSE.equals(world.getGameRuleValue(GameRules.PVP));
    }

    private static boolean isScoreboardFriendly(Player a, Player b) {
        Scoreboard board = a.getScoreboard();
        Team teamA = board.getEntityTeam(a);
        if (teamA == null || teamA.allowFriendlyFire()) return false;
        return teamA.equals(board.getEntityTeam(b));
    }
}
