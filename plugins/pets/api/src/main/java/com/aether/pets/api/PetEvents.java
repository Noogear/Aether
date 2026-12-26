package com.aether.pets.api;

import org.jspecify.annotations.Nullable;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Objects;

/**
 * Bukkit lifecycle events emitted by {@code AetherPets}.
 */
public final class PetEvents {

    private PetEvents() {}

    /** Owner-thread veto point before a scene or selection is published. */
    public static final class PreSpawn extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();
        private final Player owner;
        private final PetDefinition definition;
        private boolean cancelled;

        public PreSpawn(Player owner, PetDefinition definition) {
            this.owner = owner;
            this.definition = definition;
        }

        public Player owner() { return owner; }
        public PetDefinition definition() { return definition; }
        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean value) { cancelled = value; }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    /** Fired after a pet finishes spawning for its owner. */
    public static final class Spawn extends Event {
        private static final HandlerList HANDLERS = new HandlerList();

        private final Player owner;
        private final ActivePet pet;

        public Spawn(Player owner, ActivePet pet) {
            this.owner = Objects.requireNonNull(owner, "owner");
            this.pet = Objects.requireNonNull(pet, "pet");
        }

        public Player owner() { return owner; }
        public ActivePet pet() { return pet; }

        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    /** Fired when a pet is despawned for its owner. */
    public static final class Despawn extends Event {
        private static final HandlerList HANDLERS = new HandlerList();

        private final ActivePet pet;

        public Despawn(ActivePet pet) {
            this.pet = Objects.requireNonNull(pet, "pet");
        }

        public ActivePet pet() { return pet; }

        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    /** Fired before switching a player's selected pet template; cancellable. */
    public static final class Switch extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();

        private final Player owner;
        private final @Nullable PetDefinition previous;
        private final PetDefinition next;
        private boolean cancelled;

        public Switch(Player owner, @Nullable PetDefinition previous, PetDefinition next) {
            this.owner = Objects.requireNonNull(owner, "owner");
            this.previous = previous;
            this.next = Objects.requireNonNull(next, "next");
        }

        public Player owner() { return owner; }
        public @Nullable PetDefinition previous() { return previous; }
        public PetDefinition next() { return next; }

        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean cancel) { this.cancelled = cancel; }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    /** Fired before dispatching a player click to pet interaction handlers; cancellable. */
    public static final class Interact extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();

        private final PetInteractionHandler.Context context;
        private boolean cancelled;

        public Interact(PetInteractionHandler.Context context) {
            this.context = Objects.requireNonNull(context, "context");
        }

        public PetInteractionHandler.Context context() { return context; }

        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean cancel) { this.cancelled = cancel; }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    /** Fired before a pet action starts playing; cancellable. May fire asynchronously in shard callbacks. */
    public static final class ActionStart extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();

        private final ActivePet pet;
        private final String actionId;
        private final PetAction.Category category;
        private boolean cancelled;

        public ActionStart(ActivePet pet, String actionId, PetAction.Category category) {
            super(Bukkit.getServer() != null && !Bukkit.isPrimaryThread());
            this.pet = Objects.requireNonNull(pet, "pet");
            this.actionId = Objects.requireNonNull(actionId, "actionId");
            this.category = Objects.requireNonNull(category, "category");
        }

        public ActivePet pet() { return pet; }
        public String actionId() { return actionId; }
        public PetAction.Category category() { return category; }

        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean cancel) { this.cancelled = cancel; }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    /** Fired when a pet action finishes, is preempted, or is cancelled. May fire asynchronously in shard callbacks. */
    public static final class ActionEnd extends Event {
        private static final HandlerList HANDLERS = new HandlerList();

        private final ActivePet pet;
        private final String actionId;
        private final PetAction.StopReason reason;

        public ActionEnd(ActivePet pet, String actionId, PetAction.StopReason reason) {
            super(Bukkit.getServer() != null && !Bukkit.isPrimaryThread());
            this.pet = Objects.requireNonNull(pet, "pet");
            this.actionId = Objects.requireNonNull(actionId, "actionId");
            this.reason = Objects.requireNonNull(reason, "reason");
        }

        public ActivePet pet() { return pet; }
        public String actionId() { return actionId; }
        public PetAction.StopReason reason() { return reason; }

        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }
}
