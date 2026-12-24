package com.aether.pets.api;

import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

/**
 * Extension contract for scripted or native pet choreography actions.
 */
public interface PetAction {

    /** Priority buckets controlling action preemption order. */
    enum Category {
        IDLE(10),
        REACTION(15),
        APPEARANCE(20),
        EMOTE(30),
        COMBAT(40);

        private final int priority;

        Category(int priority) {
            this.priority = priority;
        }

        public int priority() {
            return priority;
        }
    }

    /** Result returned when attempting to play an action on an active pet. */
    enum Result {
        STARTED,
        BLOCKED,
        NOT_FOUND,
        CANCELLED, EXPIRED, FAILED, UNSUPPORTED
    }

    /** Termination reason supplied to {@link #onEnd(Context, StopReason)}. */
    enum StopReason {
        COMPLETED,
        PREEMPTED,
        OWNER_MOVED,
        CANCELLED,
        DESPAWNED
    }

    /** Per-tick execution view passed to action lifecycle hooks. */
    interface Context {
        ActivePet pet();

        int tick();

        int durationTicks();

        double progress();

        double ownerX();
        double ownerZ();
        void offset(double right, double up, double forward);
        void pose(org.bukkit.entity.Pose pose);
        void equip(org.bukkit.inventory.EquipmentSlot slot, org.bukkit.inventory.@Nullable ItemStack stack);
        void sound(net.kyori.adventure.sound.Sound sound);
        void particle(org.bukkit.Particle type);
    }

    /** Stable registration descriptor. Each successful playback obtains its own state. */
    interface Factory {
        String id();
        boolean supports(EntityType type);
        PetAction create(EntityType type);
    }

    String id();

    Category category();

    int durationTicks();

    default boolean supports(EntityType entityType) {
        return true;
    }

    default void onStart(Context ctx) {}

    void onTick(Context ctx);

    default void onEnd(Context ctx, StopReason reason) {}
}
