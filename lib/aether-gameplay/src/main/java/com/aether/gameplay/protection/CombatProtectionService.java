package com.aether.gameplay.protection;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.RegistryHub;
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

    /** Diplomatic or team relationship between two entities for friendly-fire checks. */
    public enum TeamRelation {
        SAME_TEAM,
        ALLY,
        NEUTRAL,
        ENEMY
    }

    /** Pluggable provider resolving team or party relationships between entities. */
    public interface TeamRelationProvider {
        String id();
        default int priority() { return 0; }
        TeamRelation relation(Entity first, Entity second);
    }

    /** Pluggable provider deciding whether an attacker may damage a victim entity. */
    public interface CombatProvider {
        String id();
        default int priority() { return 0; }
        ProviderDecision canDamage(Entity attacker, Entity victim);
    }

    private final @Nullable ProtectionService protectionService;
    private final Predicate<World> pvpEnabledChecker;
    private final AetherRegistry<TeamRelationProvider> teamProviders;
    private final AetherRegistry<CombatProvider> combatProviders;

    public CombatProtectionService(@Nullable ProtectionService protectionService) {
        this(protectionService, CombatProtectionService::isWorldPvpEnabled,
                AetherRegistry.create("team_relation_provider"), AetherRegistry.create("combat_provider"));
    }

    public CombatProtectionService(@Nullable ProtectionService protectionService, RegistryHub hub) {
        this(protectionService, CombatProtectionService::isWorldPvpEnabled,
                Objects.requireNonNull(hub, "hub").getOrCreate(GameplayRegistries.TEAM_RELATION_PROVIDER),
                hub.getOrCreate(GameplayRegistries.COMBAT_PROVIDER));
    }

    CombatProtectionService(@Nullable ProtectionService protectionService, Predicate<World> pvpEnabledChecker) {
        this(protectionService, pvpEnabledChecker,
                AetherRegistry.create("team_relation_provider"), AetherRegistry.create("combat_provider"));
    }

    private CombatProtectionService(
            @Nullable ProtectionService protectionService,
            Predicate<World> pvpEnabledChecker,
            AetherRegistry<TeamRelationProvider> teamProviders,
            AetherRegistry<CombatProvider> combatProviders
    ) {
        this.protectionService = protectionService;
        this.pvpEnabledChecker = Objects.requireNonNull(pvpEnabledChecker, "pvpEnabledChecker");
        this.teamProviders = teamProviders;
        this.combatProviders = combatProviders;
    }

    public ResourceScope.Registration registerTeamProvider(TeamRelationProvider provider) {
        Objects.requireNonNull(provider, "provider");
        return teamProviders.register(provider.id(), provider, provider.id(), provider.priority(), List.of());
    }

    public boolean unregisterTeamProvider(String id) {
        return teamProviders.unregister(Objects.requireNonNull(id, "id"));
    }

    public ResourceScope.Registration registerCombatProvider(CombatProvider provider) {
        Objects.requireNonNull(provider, "provider");
        return combatProviders.register(provider.id(), provider, provider.id(), provider.priority(), List.of());
    }

    public boolean unregisterCombatProvider(String id) {
        return combatProviders.unregister(Objects.requireNonNull(id, "id"));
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
        TeamRelationProvider[] snapshot = teamProviders.valuesArray(TeamRelationProvider[]::new);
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
        teamProviders.clear();
        combatProviders.clear();
    }

    private boolean evaluateProviders(Entity attacker, Entity victim) {
        boolean anyAllow = false;
        CombatProvider[] snapshot = combatProviders.valuesArray(CombatProvider[]::new);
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
            return protectionService.canPerform(
                    player.getUniqueId(), victim.getWorld(),
                    (int) Math.floor(victim.getX()), (int) Math.floor(victim.getY()), (int) Math.floor(victim.getZ()),
                    action
            ).allowed();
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
