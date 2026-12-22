package com.aether.pets.app.headless;

import com.aether.engine.item.InventoryOps;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.TextTags;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.action.ActionOp;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.config.PetsVisualConfig;
import com.aether.pets.app.pet.PetEquipmentController;
import com.aether.pets.app.pet.PetManagerImpl;
import net.kyori.adventure.sound.Sound;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * Shared equipment mutation logic reused by both 6-tier pet click interactions and headless
 * {@code /apets equip} / {@code /apets admin equip clear} commands.
 */
public final class PetEquipmentActions {

    private final PetManagerImpl manager;
    private final MessageCatalog messages;

    public PetEquipmentActions(PetManagerImpl manager, MessageCatalog messages) {
        this.manager = manager;
        this.messages = messages;
    }

    /** Attempts to equip or unequip {@code handItem} on {@code owner}'s selected pet. */
    public boolean handleClickEquip(Player owner, ItemStack handItem, boolean silent) {
        var interCfg = manager.configHandle().get().visual().interaction();
        if (manager.equipmentController().isUnequipItem(handItem, interCfg.filter(), manager.items())) {
            return clearEquipment(owner, owner, null, silent);
        }
        return equipItem(owner, owner, handItem, null, true, silent);
    }

    /** Equips {@code item} onto {@code target}'s selected pet in COSMETIC or PHYSICAL mode. */
    public boolean equipItem(
            CommandSender feedback, Player target, ItemStack item,
            @Nullable EquipmentSlot explicitSlot, boolean consumeFromMainHand, boolean silent
    ) {
        PetUserData data = manager.userData(target.getUniqueId()).orElse(null);
        CompiledPetTemplate tpl = data != null ? manager.catalog().find(data.selectedPetId()) : null;
        if (data == null || tpl == null) {
            send(feedback, silent, "pet.no-active");
            return false;
        }
        PetsVisualConfig.InteractionConfig interCfg = manager.configHandle().get().visual().interaction();
        if (!manager.equipmentController().isAllowed(item, interCfg.filter(), manager.items())) {
            send(feedback, silent, "pet.equip-blocked");
            return false;
        }
        EntityType entityType = tpl.definition().appearance().entityType();
        EquipmentSlot slot = explicitSlot != null ? explicitSlot
                : EntityCapabilityTable.resolveTargetSlot(entityType, item, interCfg.filter().allowCustomHats()).orElse(null);
        if (slot == null) {
            send(feedback, silent, "pet.equip-unsupported");
            return false;
        }
        String petId = tpl.definition().id();
        String slotKey = canonicalSlotKey(slot);
        ItemStack copy = item.clone();
        copy.setAmount(1);
        String encoded = manager.equipmentController().encodeItem(copy);
        if (interCfg.equip().mode() == PetsVisualConfig.EquipMode.PHYSICAL
                && target.getGameMode() != GameMode.CREATIVE && consumeFromMainHand) {
            returnPreviousIfPhysical(target, data, petId, slotKey);
            decrementMainHand(target);
        }
        manager.updateEquipment(target, petId, cur -> cur.withEquipmentForPet(petId, slotKey, encoded));
        playFeedbackSound(target, interCfg.equipSound());
        send(feedback, silent, "pet.equipped",
                TextTags.of("item", copy.getType().name(), "slot", localizedSlot(slotKey)));
        return true;
    }

    /** Clears one slot or all custom equipment on {@code target}'s selected pet. */
    public boolean clearEquipment(
            CommandSender feedback, Player target, @Nullable EquipmentSlot explicitSlot, boolean silent
    ) {
        PetUserData data = manager.userData(target.getUniqueId()).orElse(null);
        if (data == null) {
            send(feedback, silent, "pet.no-active");
            return false;
        }
        String petId = data.selectedPetId();
        Map<String, String> existing = data.equipmentForPet(petId);
        if (existing.isEmpty()) {
            return false;
        }
        PetsVisualConfig.InteractionConfig interCfg = manager.configHandle().get().visual().interaction();
        boolean physical = interCfg.equip().mode() == PetsVisualConfig.EquipMode.PHYSICAL
                && target.getGameMode() != GameMode.CREATIVE;
        String slotKey = explicitSlot != null ? canonicalSlotKey(explicitSlot) : null;
        if (physical) {
            if (slotKey != null) {
                returnEncoded(target, existing.get(slotKey));
            } else {
                existing.values().forEach(enc -> returnEncoded(target, enc));
            }
        }
        manager.updateEquipment(target, petId, cur -> slotKey != null
                ? cur.withoutEquipmentSlot(petId, slotKey)
                : cur.withoutEquipmentForPet(petId));
        playFeedbackSound(target, interCfg.unequipSound());
        send(feedback, silent, "pet.equip-cleared");
        return true;
    }

    /** Returns the canonical persisted key matching {@link PetEquipmentController#parseSlot}. */
    public static String canonicalSlotKey(EquipmentSlot slot) {
        return switch (slot) {
            case HEAD -> "helmet";
            case CHEST -> "chestplate";
            case LEGS -> "leggings";
            case FEET -> "boots";
            case HAND -> "main-hand";
            case OFF_HAND -> "off-hand";
            case BODY -> "body";
            case SADDLE -> "saddle";
        };
    }

    private String localizedSlot(String slotKey) {
        String langKey = "equipment.slot." + switch (slotKey) {
            case "chestplate" -> "chest-plate";
            default -> slotKey;
        };
        return net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(messages.render(langKey));
    }

    private void returnPreviousIfPhysical(Player target, PetUserData data, String petId, String slotKey) {
        returnEncoded(target, data.equipmentForPet(petId, slotKey));
    }

    private void returnEncoded(Player target, @Nullable String base64) {
        ItemStack prev = manager.equipmentController().decodeItem(base64);
        if (prev != null && !EntityCapabilityTable.isAir(prev.getType())) {
            InventoryOps.insertOrDrop(target, prev, prev.getAmount());
        }
    }

    private static void decrementMainHand(Player target) {
        ItemStack hand = target.getInventory().getItemInMainHand();
        if (hand.getAmount() <= 1) {
            target.getInventory().setItemInMainHand(null);
        } else {
            hand.setAmount(hand.getAmount() - 1);
            target.getInventory().setItemInMainHand(hand);
        }
    }

    private static void playFeedbackSound(Player player, String compactSpec) {
        Sound sound = ActionOp.parseCompactSound(compactSpec);
        if (sound != null) {
            player.playSound(sound);
        }
    }

    private void send(CommandSender sender, boolean silent, String key, net.kyori.adventure.text.minimessage.tag.resolver.TagResolver... tags) {
        if (!silent) {
            messages.send(sender, key, tags);
        }
    }
}
