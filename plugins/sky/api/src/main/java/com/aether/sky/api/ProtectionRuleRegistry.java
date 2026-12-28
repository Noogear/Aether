package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;

import java.util.List;

/** Adds scoped target rules to the current policy. Configured targets take precedence. */
@ThreadSafe
public interface ProtectionRuleRegistry {
    /** Categorized action slot evaluated by protection listeners and SPI bridges. */
    enum ActionSlot {
        BREAK("break", true),
        PLACE("place", true),
        INTERACT_BLOCK("interact-block", true),
        PHYSICAL("physical", true),
        PROJECTILE_HITS("projectile-hits", true),
        PROJECTILE_TAGS("projectile-tags", true),
        BUCKET_RULES("bucket-rules", false),
        USE_ITEM("use-item", false),
        INTERACT_ENTITY("interact-entity", false),
        DAMAGE_ENTITY("damage-entity", false),
        OPEN_CONTAINER("open-container", false);

        private final String yamlKey;
        private final boolean blockTarget;

        ActionSlot(String yamlKey, boolean blockTarget) {
            this.yamlKey = yamlKey;
            this.blockTarget = blockTarget;
        }

        public String yamlKey() { return yamlKey; }
        public boolean isBlockTarget() { return blockTarget; }
    }

    /** Installs an ordered rule after Sky is ready. Close the handle to remove it. */
    Registration register(String id, ActionSlot slot, List<String> targets, String permission);
}
