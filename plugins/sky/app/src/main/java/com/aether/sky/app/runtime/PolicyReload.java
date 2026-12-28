package com.aether.sky.app.runtime;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.sky.app.permission.IslandGridDirectory;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;

/** Compiles both policy files against the same registry and publishes one validated revision. */
final class PolicyReload implements Reloadable {
    private final SkyRuntime sky;

    PolicyReload(SkyRuntime sky) { this.sky = sky; }

    @Override public String reloadName() { return "sky-policies"; }
    @Override public StageId stage() { return StageId.DOMAIN_CONTENT; }
    @Override public Set<StageId> dependsOn() { return Set.of(StageId.CORE_CONFIG); }

    private void checkLifecycle(boolean standby) {
        if (!sky.installed || sky.storage == null || sky.ready() == standby || sky.startupError() != null) {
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
        var repo = standby ? null : sky.repository();
        var io = sky.plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
        IslandGridDirectory.Index index = io.supply(() -> tables.db.readSnapshot(s -> {
            var candidate = sky.flags.preparePolicy(files, tables, s);
            return repo == null ? null : repo.prepare(s, candidate);
        })).join();
        return new Durable() {
            @Override public Executor commitExecutor() { return standby ? Runnable::run : io; }

            @Override public void commit() {
                var finished = new CompletableFuture<Void>();
                synchronized (sky.bootstrap) {
                    checkLifecycle(standby);
                    if (sky.repo != repo || sky.profile() != profile || sky.storage().tables() != tables
                            || sky.flags.currentState() != previous) {
                        throw new IllegalStateException("Sky state changed during reload");
                    }
                    if (standby) {
                        sky.flags.stageStartupPolicy(files);
                        return;
                    }
                    sky.bootstrap.awaitPublication(finished);
                }
                try {
                    Objects.requireNonNull(repo).install(Objects.requireNonNull(previous), Objects.requireNonNull(index));
                } finally {
                    finished.complete(null);
                }
            }

            @Override public void afterCommit() {
                if (!standby) sky.bootstrap.refreshViews();
            }
        };
    }

    IslandPermissions.PolicyFiles loadPolicies() {
        return new IslandPermissions.PolicyFiles(load("permissions.yml", PermissionPolicyConfig::parse),
                load("protection.yml", ProtectionRuleConfig::parse));
    }

    private <T> T load(String name, BiFunction<YamlSection, ConfigDiagnostics, @Nullable T> decode) {
        return ConfigHandle.builder(name, sky.plugin.getDataPath().resolve(name), decode)
                .defaultResource(() -> sky.plugin.getResource(name))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING).build().get();
    }
}
