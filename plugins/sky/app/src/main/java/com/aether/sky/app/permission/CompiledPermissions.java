package com.aether.sky.app.permission;

import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import org.jspecify.annotations.Nullable;

import java.util.BitSet;

/** One packed row per dimension, followed by its unconditional action slots. */
public final class CompiledPermissions {
    static final int SLOTS = ActionSlot.values().length;
    private final BitSet allowed;
    private final int width;

    CompiledPermissions(BitSet allowed, int width, int dimensions, ActionTargetClassifier classifier) {
        this.allowed = allowed;
        this.width = width;
        for (int i = 0; i < dimensions; i++) {
            int slots = classifier.unrestrictedSlots(this, i);
            while (slots != 0) {
                allowed.set((i + 1) * width - SLOTS + Integer.numberOfTrailingZeros(slots));
                slots &= slots - 1;
            }
        }
    }

    private CompiledPermissions(BitSet allowed, int width) {
        this.allowed = allowed;
        this.width = width;
    }

    static CompiledPermissions owner(IslandPolicy[] dimensions, int width) {
        var combined = new BitSet(width * dimensions.length);
        for (int i = 0; i < dimensions.length; i++) {
            var row = dimensions[i].owner().allowed;
            for (int bit = row.nextSetBit(0); bit >= 0; bit = row.nextSetBit(bit + 1)) {
                combined.set(i * width + bit);
            }
        }
        return new CompiledPermissions(combined, width);
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof CompiledPermissions p && width == p.width && allowed.equals(p.allowed);
    }

    @Override
    public int hashCode() { return 31 * width + allowed.hashCode(); }

    boolean allows(int index, ActionTargetClassifier.Match match) {
        return match.rule() == null && !match.primary().rule() && denied(index, match.primary(), match.secondary()) == null;
    }

    public @Nullable Flag denied(int index, Flag first, @Nullable Flag second) {
        int base = index * width;
        if (!allowed.get(base + first.id())) return first;
        return second == null || allowed.get(base + second.id()) ? null : second;
    }

    boolean unrestricted(int index, ActionSlot slot) {
        return allowed.get((index + 1) * width - SLOTS + slot.ordinal());
    }

    public boolean unrestricted(int index, ProtectionAction action, ActionTargetClassifier classifier) {
        return switch (action) {
            case BREAK -> classifier.unrestricted(this, index, ActionSlot.BREAK);
            case INTERACT -> classifier.unrestricted(this, index, ActionSlot.INTERACT_BLOCK);
            case CUSTOM_BLOCK_BREAK, FURNITURE_BREAK -> classifier.unrestricted(this, index, ActionSlot.BREAK)
                    && allows(index, classifier.classifyCustomBlockAction(action, null));
            case CUSTOM_BLOCK_PLACE, FURNITURE_PLACE -> classifier.unrestricted(this, index, ActionSlot.PLACE)
                    && allows(index, classifier.classifyCustomBlockAction(action, null));
            case CUSTOM_BLOCK_INTERACT, FURNITURE_INTERACT -> classifier.unrestricted(this, index, ActionSlot.INTERACT_BLOCK)
                    && allows(index, classifier.classifyCustomBlockAction(action, null));
            default -> false;
        };
    }
}
