package com.aether.pets.app.headless;

import com.aether.engine.protocol.VirtualInteraction;
import com.aether.pets.api.PetEvents;
import com.aether.pets.api.PetInteractionHandler;
import com.aether.pets.app.action.ActionTriggers;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.config.PetsVisualConfig;
import com.aether.pets.app.pet.ActivePetImpl;
import com.aether.pets.app.pet.PetManagerImpl;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Dispatches virtual pet clicks through debounce, {@link PetEvents.Interact}, custom SPI handlers,
 * and the 6-tier built-in chain: equip/unequip, sneak-menu, feed, left-click, petting, non-owner.
 */
public final class PetInteractionRouter {

    private static final String DEBOUNCE_KEY = "aetherpets:interact_debounce";

    private final PetManagerImpl manager;
    private final PetEquipmentActions equipActions;
    private final PetMenuCoordinator menus;

    public PetInteractionRouter(
            PetManagerImpl manager, PetEquipmentActions equipActions, PetMenuCoordinator menus
    ) {
        this.manager = manager;
        this.equipActions = equipActions;
        this.menus = menus;
        manager.registerInteraction(new Builtin("pets:click", -100, this::routeClick));
        manager.registerInteraction(new Builtin("pets:equip", -200, c -> c.isOwner() && right(c)
                && tryHandleEquip(c.actor(), c.type() == PetInteractionHandler.Type.SNEAK_RIGHT_CLICK)));
        manager.registerInteraction(new Builtin("pets:menu", -300, c -> c.isOwner()
                && c.type() == PetInteractionHandler.Type.SNEAK_RIGHT_CLICK
                && manager.configHandle().get().visual().interaction().sneakRightClickMenu()
                && menus.isEnabled() && menus.openDefault(c.actor())));
        manager.registerInteraction(new Builtin("pets:feed", -400, c -> c.isOwner() && right(c)
                && tryHandleFeed(c.actor(), (ActivePetImpl) c.pet(), triggers().feed())));
        manager.registerInteraction(new Builtin("pets:petting", -500, c -> c.isOwner() && right(c)
                && triggerClickRule(c.actor(), (ActivePetImpl) c.pet(), "petting", triggers().petting())));
    }

    /** Builds a direct, main-hand-only actor route once per interactable pet. */
    public VirtualInteraction.EntityRoute route(UUID ownerId) {
        return new VirtualInteraction.EntityRoute(manager.plugin().scheduler(), org.bukkit.inventory.EquipmentSlot.HAND,
                (actor, event) -> handleOnActorThread(ownerId, actor, event));
    }

    /** Evaluates the interaction chain directly on {@code actor}'s owning entity thread. */
    private boolean handleOnActorThread(UUID ownerId, Player actor, VirtualInteraction event) {
        ActivePetImpl pet = manager.livePet(ownerId);
        if (pet == null || !pet.isActive()) {
            return false;
        }
        var interCfg = manager.configHandle().get().visual().interaction();
        if (!accepts(actor, pet, event, interCfg.hitbox().mode())) return false;
        if (interCfg.debounceMs() > 0L
                && !manager.cooldowns().tryAcquire(actor.getUniqueId(), DEBOUNCE_KEY, Duration.ofMillis(interCfg.debounceMs()))) {
            return false;
        }
        PetInteractionHandler.Type type = classifyClick(event);
        boolean isOwner = actor.getUniqueId().equals(ownerId);
        var ctx = new PetInteractionHandler.Context(actor, pet, type, isOwner);
        if (!new PetEvents.Interact(ctx).callEvent()) {
            return false;
        }
        return dispatch(ctx);
    }

    private boolean dispatch(PetInteractionHandler.Context ctx) {
        List<PetInteractionHandler> custom = manager.interactionHandlers();
        for (int i = 0, n = custom.size(); i < n; i++) {
            var handler = custom.get(i);
            try {
                if (handler.handle(ctx)) return true;
            } catch (RuntimeException failure) {
                manager.plugin().getSLF4JLogger().error("Interaction {} failed", handler.id(), failure);
            }
        }
        return false;
    }

    private record Builtin(String id, int priority, java.util.function.Predicate<Context> operation)
            implements PetInteractionHandler {
        public boolean handle(Context context) { return operation.test(context); }
    }

    private static boolean right(PetInteractionHandler.Context c) {
        return c.type() == PetInteractionHandler.Type.RIGHT_CLICK || c.type() == PetInteractionHandler.Type.SNEAK_RIGHT_CLICK;
    }

    private ActionTriggers.InteractionTriggers triggers() {
        return manager.actionCoordinator().triggers().interaction();
    }

    private boolean routeClick(PetInteractionHandler.Context c) {
        var pet = (ActivePetImpl) c.pet();
        if (!c.isOwner()) return triggerClickRule(c.actor(), pet, "non_owner", triggers().nonOwner());
        return switch (c.type()) {
            case LEFT_CLICK -> triggerClickRule(c.actor(), pet, "left_click", triggers().leftClick());
            case SNEAK_LEFT_CLICK -> triggerClickRule(c.actor(), pet, "shift_left_click", triggers().shiftLeftClick());
            default -> false;
        };
    }

    private boolean tryHandleEquip(Player actor, boolean sneaking) {
        var interCfg = manager.configHandle().get().visual().interaction();
        if (!interCfg.equip().enabled()) {
            return false;
        }
        if (interCfg.equip().requireSneak() && !sneaking) {
            return false;
        }
        ItemStack hand = actor.getInventory().getItemInMainHand();
        if (EntityCapabilityTable.isAir(hand.getType())) {
            return false;
        }
        boolean hasFallback = (sneaking && interCfg.sneakRightClickMenu() && menus.isEnabled())
                || (triggers().feed().enabled() && triggers().feed().matcher() != null && triggers().feed().matcher().matches(hand));
        return equipActions.handleClickEquip(actor, hand, hasFallback);
    }

    private boolean tryHandleFeed(Player actor, ActivePetImpl pet, ActionTriggers.FeedTrigger feed) {
        if (!feed.enabled() || feed.matcher() == null) {
            return false;
        }
        ItemStack hand = actor.getInventory().getItemInMainHand();
        if (EntityCapabilityTable.isAir(hand.getType()) || !feed.matcher().matches(hand)) {
            return false;
        }
        if (feed.cooldownMs() > 0L
                && !manager.cooldowns().tryAcquire(actor.getUniqueId(), "aetherpets:feed", Duration.ofMillis(feed.cooldownMs()))) {
            return false;
        }
        String picked = feed.actions().pick(ThreadLocalRandom.current());
        if (picked == null) {
            return false;
        }
        if (feed.consumeItem() && actor.getGameMode() != GameMode.CREATIVE) {
            equipActions.feed(actor, pet, picked, hand);
            return true;
        }
        pet.playAction(picked);
        return true;
    }

    private boolean triggerClickRule(
            Player actor, ActivePetImpl pet, String bucket, ActionTriggers.@Nullable ClickTrigger rule
    ) {
        if (rule == null || !rule.enabled()) {
            return false;
        }
        if (rule.cooldownMs() > 0L
                && !manager.cooldowns().tryAcquire(actor.getUniqueId(), "aetherpets:click:" + bucket, Duration.ofMillis(rule.cooldownMs()))) {
            return false;
        }
        String picked = rule.actions().pick(ThreadLocalRandom.current());
        if (picked == null) {
            return false;
        }
        pet.playAction(picked);
        return true;
    }

    /** Normalizes raw protocol click kind and sneak flag into {@link PetInteractionHandler.Type}. */
    public static PetInteractionHandler.Type classifyClick(VirtualInteraction event) {
        boolean attack = event.kind() == VirtualInteraction.Kind.ATTACK;
        if (event.sneaking()) {
            return attack ? PetInteractionHandler.Type.SNEAK_LEFT_CLICK : PetInteractionHandler.Type.SNEAK_RIGHT_CLICK;
        }
        return attack ? PetInteractionHandler.Type.LEFT_CLICK : PetInteractionHandler.Type.RIGHT_CLICK;
    }

    private static final double MAX_INTERACT_REACH_SQ = 42.25D;

    private static boolean accepts(Player actor, ActivePetImpl pet, VirtualInteraction event, PetsVisualConfig.HitboxMode mode) {
        if (mode == PetsVisualConfig.HitboxMode.NONE || !pet.definition().behavior().interactable()
                || !actor.hasPermission("aetherpets.use")
                || !pet.scene().acceptsInteraction(actor.getUniqueId(), event.entityId())
                || !actor.getWorld().getUID().equals(pet.worldId())) {
            return false;
        }
        var eye = actor.getEyeLocation();
        double dx = eye.getX() - pet.x();
        double dy = eye.getY() - pet.y();
        double dz = eye.getZ() - pet.z();
        return dx * dx + dy * dy + dz * dz <= MAX_INTERACT_REACH_SQ;
    }
}
