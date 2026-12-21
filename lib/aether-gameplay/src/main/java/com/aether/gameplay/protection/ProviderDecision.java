package com.aether.gameplay.protection;

/** Three-state decision returned by {@link ProtectionProvider} and {@link CombatProtectionService.CombatProvider}. */
public enum ProviderDecision {
    /** Authoritatively permits the action (skips fallback event probing when no provider denies). */
    ALLOW,
    /** Authoritatively forbids the action immediately (overrides all other providers). */
    DENY,
    /** Provider does not claim jurisdiction over the target location or entities. */
    ABSTAIN
}
