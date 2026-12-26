package com.aether.sky.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import org.jspecify.annotations.Nullable;

import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;

/** Compiles both policy files against the same registry and publishes one validated revision. */
final class SkyPolicyBundle implements Reloadable {
    private final SkyRuntime sky;

    SkyPolicyBundle(SkyRuntime sky, ComponentContext context) {
        this.sky = sky;
        sky.flags.stageStartupPolicy(loadPolicies());
        context.registerReloadable(this);
    }

    @Override public String reloadName() { return "sky-policies"; }
    @Override public StageId stage() { return StageId.DOMAIN_CONTENT; }
    @Override public Set<StageId> dependsOn() { return Set.of(StageId.CORE_CONFIG); }

    private void checkLifecycle(boolean standby) {
        if (sky.storage == null || sky.ready() == standby || sky.bootstrap.startupError() != null) {
            throw new IllegalStateException("Sky policies are unavailable during startup");
        }
    }

    @Override
    public Prepared prepareReload() {
        var profile = sky.profile();
        boolean standby = profile == null;
        checkLifecycle(standby);
        var tables = sky.storage().tables();
        var previous = sky.flags.currentState();
        var files = loadPolicies();
        var candidate = tables.db.readAsync(s -> sky.flags.preparePolicy(files, tables, s)).join();
        boolean write = !standby && candidate.flagsById().length > candidate.firstNewId();
        return new Durable() {
            @Override public Executor commitExecutor() {
                return write ? sky.plugin.io(BackgroundIoExecutor.IoDomain.DATABASE) : Runnable::run;
            }

            @Override public void commit() {
                checkLifecycle(standby);
                if (sky.profile() != profile || sky.storage().tables() != tables
                        || sky.flags.currentState() != previous) {
                    throw new IllegalStateException("Sky state changed during reload");
                }
                if (write) tables.db.writeTransactionVoid(s -> PermissionRegistryStore.persistIds(tables, s, candidate));
                if (standby) sky.flags.stageStartupPolicy(files);
                else sky.flags.commitState(candidate);
            }

            @Override public void afterCommit() {
                if (!standby) sky.presence.refreshAll();
            }
        };
    }

    private IslandPermissions.PolicyFiles loadPolicies() {
        return new IslandPermissions.PolicyFiles(load("permissions.yml", PermissionPolicyConfig::parse),
                load("protection.yml", ProtectionRuleConfig::parse));
    }

    private <T> T load(String name, BiFunction<YamlSection, ConfigDiagnostics, @Nullable T> decode) {
        return ConfigHandle.builder(name, sky.plugin.getDataPath().resolve(name), decode)
                .defaultResource(() -> sky.plugin.getResource(name))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING).build().get();
    }
}
