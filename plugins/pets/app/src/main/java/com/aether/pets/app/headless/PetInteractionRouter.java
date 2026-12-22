package com.aether.pets.app.headless;

import com.aether.engine.protocol.VirtualInteraction;
import com.aether.pets.api.PetEvents;
import com.aether.pets.api.PetInteractionHandler;
import com.aether.pets.app.action.ActionTriggers;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.pet.ActivePetImpl;
import com.aether.pets.app.pet.PetManagerImpl;
import org.bukkit.Bukkit;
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
    }

    /** Entry point registered on {@link PetManagerImpl#setInteractionSink}. */
    public void onVirtualClick(UUID ownerId, VirtualInteraction event) {
        Player actor = Bukkit.getPlayer(event.playerId());
        if (actor == null || !actor.isOnline()) {
            return;
        }
        manager.plugin().scheduler().runOnEntity(actor, () -> handleOnActorThread(ownerId, actor, event), null);
    }

    /** Evaluates the interaction chain directly on {@code actor}'s owning entity thread. */
    public boolean handleOnActorThread(UUID ownerId, Player actor, VirtualInteraction event) {
        ActivePetImpl pet = manager.livePet(ownerId);
        if (pet == null || !pet.isActive()) {
            return false;
        }
        var interCfg = manager.configHandle().get().visual().interaction();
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
        List<PetInteractionHandler> custom = manager.interactionHandlers();
        for (int i = 0, n = custom.size(); i < n; i++) {
            if (custom.get(i).handle(ctx)) {
                return true;
            }
        }
        return runBuiltinChain(actor, pet, type, isOwner);
    }

    private boolean runBuiltinChain(
            Player actor, ActivePetImpl pet, PetInteractionHandler.Type type, boolean isOwner
    ) {
        ActionTriggers.InteractionTriggers triggers = manager.actionCoordinator().triggers().interaction();
        if (!isOwner) {
            return triggerClickRule(actor, pet, "non_owner", triggers.nonOwner());
        }
        if (type == PetInteractionHandler.Type.LEFT_CLICK) {
            return triggerClickRule(actor, pet, "left_click", triggers.leftClick());
        }
        if (type == PetInteractionHandler.Type.SNEAK_LEFT_CLICK) {
            return triggerClickRule(actor, pet, "shift_left_click", triggers.shiftLeftClick());
        }
        // Tier 1: Equip / Unequip (right-click or sneak-right-click depending on equip-require-sneak)
        if (tryHandleEquip(actor, type == PetInteractionHandler.Type.SNEAK_RIGHT_CLICK)) {
            return true;
        }
        // Tier 2: Sneak-right-click optional menu
        if (type == PetInteractionHandler.Type.SNEAK_RIGHT_CLICK
                && manager.configHandle().get().visual().interaction().sneakRightClickMenu()
                && menus.isEnabled()) {
            return menus.openDefault(actor);
        }
        // Tier 3: Feed with configured food items
        if (tryHandleFeed(actor, pet, triggers.feed())) {
            return true;
        }
        // Tier 5: Default owner petting reaction
        return triggerClickRule(actor, pet, "petting", triggers.petting());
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
        return equipActions.handleClickEquip(actor, hand, false);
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
            if (hand.getAmount() <= 1) {
                actor.getInventory().setItemInMainHand(null);
            } else {
                hand.setAmount(hand.getAmount() - 1);
                actor.getInventory().setItemInMainHand(hand);
            }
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
}
