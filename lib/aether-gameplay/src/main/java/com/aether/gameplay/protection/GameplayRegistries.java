package com.aether.gameplay.protection;

import com.aether.core.registry.RegistryHub;
import com.aether.core.registry.RegistryKey;

/**
 * Standard {@link RegistryKey} definitions for {@code lib:aether-gameplay}.
 */
public final class GameplayRegistries {

    public static final RegistryKey<ProtectionProvider> PROTECTION_PROVIDER =
            RegistryKey.of("aether:protection_provider", ProtectionProvider.class);

    public static final RegistryKey<CombatProtectionService.TeamRelationProvider> TEAM_RELATION_PROVIDER =
            RegistryKey.of("aether:team_relation_provider", CombatProtectionService.TeamRelationProvider.class);

    public static final RegistryKey<CombatProtectionService.CombatProvider> COMBAT_PROVIDER =
            RegistryKey.of("aether:combat_provider", CombatProtectionService.CombatProvider.class);

    public static final RegistryKey<RegionQuotaProvider> REGION_QUOTA_PROVIDER =
            RegistryKey.of("aether:region_quota_provider", RegionQuotaProvider.class);

    private GameplayRegistries() {}

    /** Ensures all standard gameplay registries exist inside {@code hub}. */
    public static void registerDefaults(RegistryHub hub) {
        hub.getOrCreate(PROTECTION_PROVIDER);
        hub.getOrCreate(TEAM_RELATION_PROVIDER);
        hub.getOrCreate(COMBAT_PROVIDER);
        hub.getOrCreate(REGION_QUOTA_PROVIDER);
    }
}
