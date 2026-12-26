package com.aether.sky.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.sky.app.IslandPermissions.LiveState;
import com.aether.sky.app.policy.ActionTargetClassifier;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.ProtectionRuleConfig;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

/**
 * Coordinates two-phase atomic loading and reloading of {@code permissions.yml} and {@code protection.yml}.
 * Validates cross-file flag references and persists newly declared custom flags during {@code prepareReload}
 * so commit/rollback is pure reference publication with zero mid-commit failure or async race.
 */
final class SkyPolicyBundle implements Reloadable {
    private static final YamlLoadOptions LOAD_OPTS = new YamlLoadOptions(ConfigInterpolator.ENV, true);

    private final SkyRuntime sky;
    private final Path permissionsFile;
    private final Path protectionFile;
    private volatile ProtectionRuleConfig stagedProtection;

    SkyPolicyBundle(SkyRuntime sky, ComponentContext context) {
        this.sky = sky;
        Path dataDir = sky.plugin.getDataPath();
        permissionsFile = dataDir.resolve("permissions.yml");
        protectionFile = dataDir.resolve("protection.yml");
        PermissionPolicyConfig initialPolicy = loadPermissions();
        sky.flags.stageStartupPolicy(initialPolicy);
        ProtectionRuleConfig initialProtection = loadProtection();
        stagedProtection = initialProtection;
        sky.classifier = compileChecked(initialProtection);
        context.registerReloadable(this);
    }

    /** Validates startup {@code protection.yml} permission keys once all built-in, custom, and addon flags are persisted. */
    void validateStartupPermissions() {
        ActionTargetClassifier.validatePermissions(stagedProtection, sky.flags::has);
    }

    @Override public String reloadName() { return "sky-policies"; }
    @Override public StageId stage() { return StageId.DOMAIN_CONTENT; }
    @Override public Set<StageId> dependsOn() { return Set.of(StageId.CORE_CONFIG); }

    @Override
    public Prepared prepareReload() {
        PermissionPolicyConfig nextPolicyCfg = loadPermissions();
        ProtectionRuleConfig nextProtCfg = loadProtection();
        ActionTargetClassifier nextClassifier = compileChecked(nextProtCfg);
        if (!sky.ready() || sky.storage == null) {
            return prepareStandby(nextPolicyCfg, nextProtCfg, nextClassifier);
        }
        LiveState previousState = Objects.requireNonNull(sky.flags.currentState(), "Missing live permission state");
        ProtectionRuleConfig previousProt = stagedProtection;
        ActionTargetClassifier previousClassifier = sky.classifier;
        LiveState candidateState = sky.db().writeTransaction(s ->
                sky.flags.preparePolicy(nextPolicyCfg, sky.storage().tables(), s));
        ActionTargetClassifier.validatePermissions(nextProtCfg, candidateState::hasFlag);
        return new Prepared() {
            @Override public void commit() {
                sky.flags.commitState(candidateState);
                stagedProtection = nextProtCfg;
                sky.classifier = nextClassifier;
            }

            @Override public void rollback() {
                sky.flags.commitState(previousState);
                stagedProtection = previousProt;
                sky.classifier = previousClassifier;
            }

            @Override public void afterCommit() {
                sky.presence.refreshAll();
            }
        };
    }

    private Prepared prepareStandby(
            PermissionPolicyConfig nextPolicyCfg, ProtectionRuleConfig nextProtCfg, ActionTargetClassifier nextClassifier
    ) {
        ProtectionRuleConfig previousProt = stagedProtection;
        ActionTargetClassifier previousClassifier = sky.classifier;
        return new Prepared() {
            @Override public void commit() {
                sky.flags.stageStartupPolicy(nextPolicyCfg);
                stagedProtection = nextProtCfg;
                sky.classifier = nextClassifier;
            }

            @Override public void rollback() {
                stagedProtection = previousProt;
                sky.classifier = previousClassifier;
            }
        };
    }

    private PermissionPolicyConfig loadPermissions() {
        YamlSync.syncFile(permissionsFile, () -> sky.plugin.getResource("permissions.yml"),
                YamlSync.SyncMode.MERGE_MISSING, YamlSync.DEFAULT_MAX_BACKUPS);
        ConfigDiagnostics diag = new ConfigDiagnostics();
        YamlSection section = YamlLoader.loadFile("permissions.yml", permissionsFile, LOAD_OPTS, diag);
        PermissionPolicyConfig parsed = (section.isEmpty() && diag.hasErrors()) ? null
                : PermissionPolicyConfig.parse(section, diag);
        diag.throwIfErrors("sky-permissions");
        return Objects.requireNonNull(parsed, "Failed to decode permissions.yml");
    }

    private ProtectionRuleConfig loadProtection() {
        YamlSync.syncFile(protectionFile, () -> sky.plugin.getResource("protection.yml"),
                YamlSync.SyncMode.MERGE_MISSING, YamlSync.DEFAULT_MAX_BACKUPS);
        ConfigDiagnostics diag = new ConfigDiagnostics();
        YamlSection section = YamlLoader.loadFile("protection.yml", protectionFile, LOAD_OPTS, diag);
        ProtectionRuleConfig parsed = (section.isEmpty() && diag.hasErrors()) ? null
                : ProtectionRuleConfig.parse(section, diag);
        diag.throwIfErrors("sky-protection");
        return Objects.requireNonNull(parsed, "Failed to decode protection.yml");
    }

    private static ActionTargetClassifier compileChecked(ProtectionRuleConfig config) {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        ActionTargetClassifier compiled = ActionTargetClassifier.compile(config, diag);
        diag.throwIfErrors("sky-protection");
        return compiled;
    }
}
