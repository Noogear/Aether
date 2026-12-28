package com.aether.sky.app.permission;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.sky.api.ProtectionRuleRegistry;
import com.aether.sky.app.permission.IslandPermissions.LiveState;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.app.policy.ProtectionRuleConfig.FlagPair;
import com.aether.sky.app.policy.ProtectionRuleConfig.TargetRule;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

/** Rebinds a single shared classifier on registration, without rebuilding island rosters. */
final class RuntimeProtectionRules implements ProtectionRuleRegistry {
    private record Rule(ActionSlot slot, TargetRule target) {}
    private final AetherRegistry<Rule> rules = AetherRegistry.create("sky_protection");
    private final IslandPermissions permissions;

    RuntimeProtectionRules(IslandPermissions permissions) { this.permissions = permissions; }

    @Override
    public synchronized Registration register(String id, ActionSlot slot, List<String> targets, String permission) {
        var live = permissions.requireLive();
        if (targets.isEmpty() || rules.contains(id)) throw new IllegalArgumentException("Empty or duplicate rule: " + id);
        var rule = new Rule(slot, new TargetRule(targets, FlagPair.of(permission)));
        var handle = rules.register(id, rule);
        try {
            bind(live);
        } catch (RuntimeException | Error failure) {
            handle.close();
            throw failure;
        }
        return () -> remove(handle);
    }

    private synchronized void remove(Registration handle) {
        handle.close();
        var live = permissions.currentState();
        if (live != null) bind(live);
    }

    synchronized void publish(LiveState state, Runnable swap) {
        // Registrations can change while a reload builds its candidate index.
        bind(state);
        swap.run();
    }

    synchronized void bind(LiveState state) {
        var base = state.global().baseClassifier();
        if (base.epoch == rules.epoch()) return;
        var next = rules.size() == 0 ? base : compile(state);
        base.current = next;
        base.epoch = rules.epoch();
    }

    private ActionTargetClassifier compile(LiveState state) {
        var config = state.files().rules();
        var merged = new EnumMap<ActionSlot, List<TargetRule>>(ActionSlot.class);
        config.rules().forEach((slot, list) -> merged.put(slot, new ArrayList<>(list)));
        int dynamic = 0;
        for (var rule : rules.values()) {
            var slot = rule.slot();
            // The compiler visits both configured projectile lists before any extension.
            var destination = slot == ActionSlot.PROJECTILE_HITS ? ActionSlot.PROJECTILE_TAGS : slot;
            merged.get(destination).add(rule.target());
            dynamic |= 1 << slot.ordinal();
            if (slot == ActionSlot.USE_ITEM) dynamic |= 1 << ActionSlot.INTERACT_ENTITY.ordinal();
            if (slot == ActionSlot.USE_ITEM || slot == ActionSlot.BUCKET_RULES) dynamic |= 1 << ActionSlot.INTERACT_BLOCK.ordinal();
        }
        var next = ActionTargetClassifier.compile(new ProtectionRuleConfig(config.defaults(), merged), state.flags());
        next.dynamicSlots = dynamic;
        return next;
    }
}
