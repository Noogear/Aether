package com.aether.engine.scene;

import org.bukkit.inventory.EquipmentSlot;

import java.util.Arrays;
import java.util.Objects;

import static net.minecraft.world.entity.EntityEvent.*;

/**
 * Immutable one-shot protocol action pulses dispatched to live viewers via {@link SceneHandle#triggerAction}.
 * Covers all MC 26.3 client entity animations without mutating persistent spawn state:
 * hand/weapon swings, hurt animations, 50+ {@code EntityEvent} skeletal/effect statuses,
 * critical/wake-up animations, and passenger mounting.
 */
public sealed interface SceneAction permits
        SceneAction.Swing,
        SceneAction.Hurt,
        SceneAction.EntityEvent,
        SceneAction.Animate,
        SceneAction.Passengers {

    /** MC 26.3 {@code SwingAnimationType} styles for {@link Swing}. */
    enum SwingStyle {
        DEFAULT,
        WHACK,
        STAB,
        NONE
    }

    /** Remaining {@code ClientboundAnimatePacket} actions in MC 26.3. */
    enum AnimationKind {
        WAKE_UP,
        CRITICAL_HIT,
        MAGIC_CRITICAL_HIT
    }

    /** MC 26.3 {@code ClientboundSwingAnimationPacket} hand/weapon swing animation. */
    record Swing(EquipmentSlot hand, SwingStyle style, int durationTicks) implements SceneAction {
        public Swing {
            Objects.requireNonNull(hand, "hand");
            Objects.requireNonNull(style, "style");
            if (hand != EquipmentSlot.HAND && hand != EquipmentSlot.OFF_HAND) {
                throw new IllegalArgumentException("Swing hand must be HAND or OFF_HAND: " + hand);
            }
            if (durationTicks < 1) {
                throw new IllegalArgumentException("durationTicks must be >= 1: " + durationTicks);
            }
        }
    }

    /** {@code ClientboundHurtAnimationPacket} hurt flash &amp; directional tilt. */
    record Hurt(float yaw) implements SceneAction {}

    /** {@code ClientboundEntityEventPacket} covering all 50+ vanilla per-mob skeletal &amp; particle events. */
    record EntityEvent(byte eventId) implements SceneAction {}

    /** {@code ClientboundAnimatePacket} wake-up and critical hit particle animations. */
    record Animate(AnimationKind kind) implements SceneAction {
        public Animate {
            Objects.requireNonNull(kind, "kind");
        }
    }

    /** {@code ClientboundSetPassengersPacket} attaching or clearing passenger entity IDs on this node. */
    record Passengers(int[] passengerEntityIds) implements SceneAction {
        private static final int[] EMPTY = new int[0];

        public Passengers {
            Objects.requireNonNull(passengerEntityIds, "passengerEntityIds");
            passengerEntityIds = passengerEntityIds.length == 0 ? EMPTY : passengerEntityIds.clone();
        }

        @Override
        public int[] passengerEntityIds() {
            return passengerEntityIds.length == 0 ? EMPTY : passengerEntityIds.clone();
        }

        int[] rawIds() {
            return passengerEntityIds;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof Passengers other && Arrays.equals(this.passengerEntityIds, other.passengerEntityIds);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(passengerEntityIds);
        }

        @Override
        public String toString() {
            return "Passengers[passengerEntityIds=" + Arrays.toString(passengerEntityIds) + "]";
        }
    }

    // Standard Swing factories
    static Swing swingMainHand() { return new Swing(EquipmentSlot.HAND, SwingStyle.DEFAULT, 6); }
    static Swing swingOffHand() { return new Swing(EquipmentSlot.OFF_HAND, SwingStyle.DEFAULT, 6); }
    static Swing swing(EquipmentSlot hand, SwingStyle style, int durationTicks) { return new Swing(hand, style, durationTicks); }

    // Hurt & Animate factories
    static Hurt hurt() { return new Hurt(0.0F); }
    static Hurt hurt(float yaw) { return new Hurt(yaw); }
    static Animate wakeUp() { return new Animate(AnimationKind.WAKE_UP); }
    static Animate criticalHit() { return new Animate(AnimationKind.CRITICAL_HIT); }
    static Animate magicCriticalHit() { return new Animate(AnimationKind.MAGIC_CRITICAL_HIT); }

    // Passengers factories
    static Passengers mount(int... passengerEntityIds) { return new Passengers(passengerEntityIds); }
    static Passengers dismountAll() { return new Passengers(new int[0]); }

    // Common MC 26.3 EntityEvent skeletal & particle animation constants
    static EntityEvent entityEvent(byte eventId) { return new EntityEvent(eventId); }
    static EntityEvent death() { return new EntityEvent(DEATH); }
    static EntityEvent startAttacking() { return new EntityEvent(START_ATTACKING); }
    static EntityEvent stopAttacking() { return new EntityEvent(STOP_ATTACKING); }
    static EntityEvent tamingFailed() { return new EntityEvent(TAMING_FAILED); }
    static EntityEvent tamingSucceeded() { return new EntityEvent(TAMING_SUCCEEDED); }
    static EntityEvent shakeWetness() { return new EntityEvent(SHAKE_WETNESS); }
    static EntityEvent eatGrass() { return new EntityEvent(EAT_GRASS); }
    static EntityEvent offerFlower() { return new EntityEvent(OFFER_FLOWER); }
    static EntityEvent villagerAngry() { return new EntityEvent(VILLAGER_ANGRY); }
    static EntityEvent villagerHappy() { return new EntityEvent(VILLAGER_HAPPY); }
    static EntityEvent witchMagic() { return new EntityEvent(WITCH_HAT_MAGIC); }
    static EntityEvent loveHearts() { return new EntityEvent(IN_LOVE_HEARTS); }
    static EntityEvent squidAnimation() { return new EntityEvent(SQUID_ANIM_SYNCH); }
    static EntityEvent armorStandWobble() { return new EntityEvent(ARMORSTAND_WOBBLE); }
    static EntityEvent foxEat() { return new EntityEvent(FOX_EAT); }
    static EntityEvent startRam() { return new EntityEvent(START_RAM); }
    static EntityEvent endRam() { return new EntityEvent(END_RAM); }
    static EntityEvent poof() { return new EntityEvent(POOF); }
    static EntityEvent tendrilsShiver() { return new EntityEvent(TENDRILS_SHIVER); }
    static EntityEvent sonicCharge() { return new EntityEvent(SONIC_CHARGE); }
    static EntityEvent snifferDiggingSound() { return new EntityEvent(SNIFFER_DIGGING_SOUND); }
    static EntityEvent armadilloPeek() { return new EntityEvent(ARMADILLO_PEEK); }
}
