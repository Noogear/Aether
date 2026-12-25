package com.aether.pets.app.headless;

import com.aether.engine.item.InventoryOps;
import com.aether.engine.text.TextTags;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetUserData.Equipment;
import com.aether.pets.api.PetUserData.Slot;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.config.PetsVisualConfig;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.pets.app.pet.ActivePetImpl;
import com.aether.pets.app.pet.PetManagerImpl;
import com.aether.pets.app.storage.PetDatabaseCodec;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared equipment mutation logic reused by both 6-tier pet click interactions and headless
 * {@code /apets equip} / {@code /apets admin equip clear} commands.
 */
public final class PetEquipmentActions {

    private final PetManagerImpl manager;
    private final PetDatabaseCodec storage;
    private final ItemTransferLedger ledger;
    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();

    private sealed interface ReplaceSpec permits ReplaceSpec.Equip, ReplaceSpec.Clear {
        @Nullable Slot targetSlot();
        String affectedPetId();

        record Equip(Slot targetSlot, String affectedPetId, boolean physical, ItemStack copy) implements ReplaceSpec {}
        record Clear(@Nullable Slot targetSlot, String affectedPetId) implements ReplaceSpec {}
    }

    public PetEquipmentActions(PetManagerImpl manager, PetDatabaseCodec storage) {
        this.storage = storage;
        this.ledger = storage.ledger();
        this.manager = manager;
    }

    /** Attempts to equip or unequip {@code handItem} on {@code owner}'s selected pet. */
    public boolean handleClickEquip(Player owner, ItemStack handItem, boolean silent) {
        if (manager.equipmentController().isUnequipItem(handItem)) {
            return clearEquipment(owner, owner, null, silent);
        }
        return equipItem(owner, owner, handItem, null, true, silent);
    }

    /** Equips {@code item} onto {@code target}'s selected pet in COSMETIC or PHYSICAL mode. */
    public boolean equipItem(
            CommandSender feedback, Player target, ItemStack item,
            @Nullable EquipmentSlot explicitSlot, boolean consumeFromMainHand, boolean silent
    ) {
        PetUserData data = manager.userStore().getOnline(target.getUniqueId());
        CompiledPetTemplate tpl = data != null ? manager.catalog().find(data.selectedPetId()) : null;
        if (data == null || tpl == null) {
            send(feedback, silent, "pet.no-active");
            return false;
        }
        PetsVisualConfig.InteractionConfig interCfg = manager.configHandle().get().visual().interaction();
        if (!interCfg.equip().enabled() || !target.hasPermission("aetherpets.equip")
                || !manager.equipmentController().isAllowed(item, interCfg.filter(), manager.items())) {
            send(feedback, silent, "pet.equip-blocked");
            return false;
        }
        EntityType entityType = tpl.definition().appearance().entityType();
        EquipmentSlot slot = EntityCapabilityTable.resolveTargetSlot(entityType, item, interCfg.filter().allowCustomHats()).orElse(null);
        if (!validSlot(explicitSlot, slot)) {
            send(feedback, silent, "pet.equip-unsupported");
            return false;
        }
        String petId = tpl.definition().id();
        String slotKey = canonicalSlotKey(slot);
        ItemStack copy = item.clone();
        copy.setAmount(1);
        String encoded = manager.equipmentController().encodeItem(copy);
        boolean physical = interCfg.equip().mode() == PetsVisualConfig.EquipMode.PHYSICAL
                && target.getGameMode() != GameMode.CREATIVE && consumeFromMainHand;
        Slot key = new Slot(petId, slotKey);
        var next = data.replace(key, new Equipment(encoded, physical, copy.getType().name()));
        return replace(feedback, target, data, next, new ReplaceSpec.Equip(key, petId, physical, copy), silent);
    }

    public static boolean validSlot(@Nullable EquipmentSlot requested, @Nullable EquipmentSlot resolved) {
        return resolved != null && (requested == null || requested == resolved);
    }

    public boolean clearEquipment(
            CommandSender feedback, Player target, @Nullable EquipmentSlot slot, boolean silent
    ) {
        return remove(feedback, target, null, slot, silent);
    }

    boolean remove(CommandSender feedback, Player target, @Nullable String storedId,
                   @Nullable EquipmentSlot slot, boolean silent) {
        var data = manager.userStore().getOnline(target.getUniqueId());
        if (data == null || !target.isOnline()) return false;
        String id = storedId != null ? storedId : data.selectedPetId();
        Slot targetSlot = slot == null ? null : new Slot(id, canonicalSlotKey(slot));
        var next = targetSlot == null ? data.withoutEquipmentForPet(id) : data.replace(targetSlot, null);
        if (next.equals(data)) {
            send(feedback, silent, "pet.equip-unsupported");
            return false;
        }
        return replace(feedback, target, data, next, new ReplaceSpec.Clear(targetSlot, id), silent);
    }

    private boolean replace(
            CommandSender sender, Player target, PetUserData before, PetUserData after,
            ReplaceSpec spec, boolean silent
    ) {
        UUID uid = before.uuid();
        if (!busy.add(uid)) {
            send(sender, silent, "pet.transfer-busy");
            return false;
        }
        try {
            CompletableFuture<List<ItemTransferLedger.Ticket>> write = switch (spec) {
                case ReplaceSpec.Equip eq when eq.physical() -> withdraw(
                        target, before, eq.targetSlot(), eq.copy(), after.customEquipment().get(eq.targetSlot()).bytes(), null
                ).thenCompose(id -> ledger.guard(id, storage.commitEquipment(before, after, eq.targetSlot(), id)));
                case ReplaceSpec.Equip eq -> storage.commitEquipment(before, after, eq.targetSlot(), null);
                case ReplaceSpec.Clear clr -> storage.commitEquipment(before, after, clr.targetSlot(), null);
            };
            write.exceptionallyCompose(error -> rollbackEquipment(uid, target, spec.affectedPetId(), error))
                    .thenCompose(tickets -> announceAndDeliver(sender, target, after, spec, tickets, silent))
                    .whenComplete((v, error) -> {
                        busy.remove(uid);
                        if (error != null) report(sender, error);
                    });
            return true;
        } catch (RuntimeException | Error failure) {
            busy.remove(uid);
            throw failure;
        }
    }

    private CompletableFuture<List<ItemTransferLedger.Ticket>> rollbackEquipment(
            UUID uid, Player target, String affectedPetId, Throwable error
    ) {
        return storage.loadEquipmentAsync(uid).thenCompose(actual -> {
            publish(uid, actual);
            manager.plugin().scheduler().runOnEntity(target, () -> manager.refreshEquipment(target, affectedPetId), null);
            return CompletableFuture.failedFuture(error);
        });
    }

    private CompletableFuture<Void> announceAndDeliver(
            CommandSender sender, Player target, PetUserData after,
            ReplaceSpec spec, List<ItemTransferLedger.Ticket> tickets, boolean silent
    ) {
        publish(after.uuid(), after.customEquipment());
        return manager.plugin().scheduler().supplyOnEntity(target, () -> {
            manager.refreshEquipment(target, spec.affectedPetId());
            switch (spec) {
                case ReplaceSpec.Clear ignored -> {
                    manager.equipmentController().feedback(target, true);
                    send(sender, silent, "pet.equip-cleared");
                }
                case ReplaceSpec.Equip eq -> {
                    manager.equipmentController().feedback(target, false);
                    send(sender, silent, "pet.equipped", TextTags.of("item", eq.copy().getType().name(),
                            "slot", localizedSlot(eq.targetSlot().name())));
                }
            }
            return tickets;
        }).thenCompose(ready -> deliverAll(target, ready).thenAccept(delivered -> {
            int remaining = ready.size() - delivered;
            if (remaining > 0) {
                send(target, false, "pet.claim-pending", TextTags.of("count", Integer.toString(remaining)));
            }
        }));
    }

    private CompletableFuture<UUID> withdraw(Player player, PetUserData before, Slot key, ItemStack copy, String bytes, @Nullable ActivePetImpl feeding) {
        int hand = player.getInventory().getHeldItemSlot();
        var config = manager.configHandle().get();
        return ledger.reserve(before.uuid(), key.pet(), key.name(), bytes).thenCompose(id -> ledger.guard(id,
                ledger.inventory(id, ItemTransferLedger.State.TAKING, before.uuid(), manager.plugin().scheduler().supplyOnEntity(player, () -> {
                    var current = player.getInventory().getItemInMainHand();
                    if (config != manager.configHandle().get() || player.getGameMode() == GameMode.CREATIVE
                            || !player.isOnline() || !current.isSimilar(copy)
                            || !(feeding == null ? player.hasPermission("aetherpets.equip")
                            : player.hasPermission("aetherpets.use") && feeding == manager.livePet(before.uuid()) && feeding.isActive())
                            || hand != player.getInventory().getHeldItemSlot()
                            || before != manager.userStore().getOnline(before.uuid())) return false;
                    decrementMainHand(player);
                    return true;
                })).thenCompose(ok -> ok ? CompletableFuture.completedFuture(id)
                        : ledger.transition(id, ItemTransferLedger.State.TAKING, ItemTransferLedger.State.VOID, before.uuid().toString())
                                .thenCompose(v -> CompletableFuture.failedFuture(new IllegalStateException("Held item or session changed"))))));
    }

    int claim(Player target, boolean silent) {
        UUID uid = target.getUniqueId();
        if (!busy.add(uid)) return 0;
        try {
            ledger.readyForOwner(uid).thenCompose(tickets -> deliverAll(target, tickets)).whenComplete((count, error) -> {
                busy.remove(uid);
                if (error != null) report(target, error);
                else send(target, silent, "pet.claimed", TextTags.of("count", count.toString()));
            });
            return 1;
        } catch (RuntimeException | Error failure) {
            busy.remove(uid);
            throw failure;
        }
    }

    private CompletableFuture<Integer> deliverAll(Player target, List<ItemTransferLedger.Ticket> tickets) {
        CompletableFuture<Integer> count = CompletableFuture.completedFuture(0);
        for (var ticket : tickets) {
            count = count.thenCompose(n -> deliver(target, ticket).thenApply(ok -> ok ? n + 1 : n));
        }
        return count;
    }

    private CompletableFuture<Boolean> deliver(Player player, ItemTransferLedger.Ticket ticket) {
        String actor = ticket.owner().toString();
        return ledger.transition(ticket.id(), ItemTransferLedger.State.READY, ItemTransferLedger.State.GIVING, actor).thenCompose(won -> {
            if (!won) return CompletableFuture.completedFuture(false);
            return ledger.guard(ticket.id(), ledger.inventory(ticket.id(), ItemTransferLedger.State.GIVING, ticket.owner(),
                    manager.plugin().scheduler().supplyOnEntity(player, () -> {
                        if (!player.isOnline()) return false;
                        ItemStack item = manager.equipmentController().decodeItem(ticket.payload());
                        return InventoryOps.insertAmount(player.getInventory(), item, 1) == 0;
                    })).thenCompose(ok -> ledger.transition(ticket.id(), ItemTransferLedger.State.GIVING,
                            ok ? ItemTransferLedger.State.DONE : ItemTransferLedger.State.READY, actor)
                    .thenApply(changed -> changed && ok)));
        });
    }

    int audit(CommandSender sender, String input) {
        String[] words = input.split(" ", 2);
        try {
            if (words[0].equals("list")) {
                int page = words.length == 1 ? 1 : Integer.parseInt(words[1]);
                auditResult(sender, ledger.page(page).thenApply(rows -> {
                    var out = new StringBuilder("Page ").append(page).append(" • ").append(rows.size());
                    for (var row : rows) out.append('\n').append(row.summary());
                    return out.toString();
                }));
                return 1;
            }
            if (words.length != 2) return 0;
            UUID id = UUID.fromString(words[1]);
            switch (words[0]) {
                case "detail" -> detail(sender, id);
                case "refund", "settle" -> auditResult(sender, ledger.transition(id, ItemTransferLedger.State.FROZEN,
                        words[0].equals("refund") ? ItemTransferLedger.State.READY : ItemTransferLedger.State.DONE,
                        sender.getName())
                        .thenApply(ok -> id + " " + (ok ? words[0] : "unchanged")));
                default -> { return 0; }
            }
            return 1;
        } catch (IllegalArgumentException invalid) {
            PetCommandSupport.feedback(manager, sender, () ->
                    sender.sendMessage("Invalid transfer audit arguments: " + invalid.getMessage()));
            return 0;
        }
    }

    private void auditResult(CommandSender sender, CompletableFuture<String> result) {
        result.whenComplete((value, ex) -> {
            if (ex != null) report(sender, ex);
            else PetCommandSupport.feedback(manager, sender, () -> sender.sendMessage(value));
        });
    }

    private void report(CommandSender sender, Throwable error) {
        manager.plugin().getSLF4JLogger().error("Pet transfer failed", error);
        send(sender, false, "common.operation-failed");
    }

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
        return manager.messages().plain(langKey);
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

    private void send(CommandSender sender, boolean silent, String key, net.kyori.adventure.text.minimessage.tag.resolver.TagResolver... tags) {
        if (!silent) {
            PetCommandSupport.feedback(manager, sender, () -> manager.messages().send(sender, key, tags));
        }
    }

    void feed(Player player, ActivePetImpl pet, String action, ItemStack hand) {
        UUID uid = player.getUniqueId();
        var data = manager.userStore().getOnline(uid);
        if (data == null || !busy.add(uid)) return;
        try {
            ItemStack copy = hand.asOne();
            Slot slot = new Slot(pet.definition().id(), "feed");
            String encoded = manager.equipmentController().encodeItem(copy);
            withdraw(player, data, slot, copy, encoded, pet)
                    .thenCompose(id -> ledger.guard(id, pet.playAction(action)
                            .handle((result, error) -> {
                                if (error != null) {
                                    manager.plugin().getSLF4JLogger().error(
                                            "Pet feed action '{}' failed for {}; refunding item {}", action, uid, id, error);
                                    return false;
                                }
                                return result == PetAction.Result.STARTED;
                            })
                            .thenCompose(started -> ledger.transition(id, ItemTransferLedger.State.TAKING,
                                    started ? ItemTransferLedger.State.DONE : ItemTransferLedger.State.READY, uid.toString())
                                    .thenCompose(changed -> {
                                        if (started || !changed) return CompletableFuture.completedFuture(0);
                                        var ticket = new ItemTransferLedger.Ticket(id, uid, slot.pet(), slot.name(),
                                                encoded, ItemTransferLedger.State.READY, uid.toString(),
                                                System.currentTimeMillis(), "");
                                        return deliver(player, ticket).thenApply(ok -> ok ? 0 : 1);
                                    }))))
                    .whenComplete((pendingCount, failure) -> {
                        busy.remove(uid);
                        if (failure != null) report(player, failure);
                        else if (pendingCount != null && pendingCount > 0) {
                            send(player, false, "pet.claim-pending", TextTags.of("count", pendingCount.toString()));
                        }
                    });
        } catch (RuntimeException | Error failure) {
            busy.remove(uid);
            throw failure;
        }
    }

    private void detail(CommandSender sender, UUID id) {
        ledger.findById(id).whenComplete((ticket, error) -> {
            if (error != null) report(sender, error);
            else PetCommandSupport.feedback(manager, sender, () -> {
                if (ticket == null) {
                    sender.sendMessage("Unknown transfer " + id);
                    return;
                }
                String itemSummary;
                try {
                    itemSummary = manager.equipmentController().decodeItem(ticket.payload()).toString();
                } catch (RuntimeException invalid) {
                    manager.plugin().getSLF4JLogger().error("Corrupt equipment payload in transfer {}", id, invalid);
                    itemSummary = "[unreadable: " + invalid.getMessage() + "]";
                }
                sender.sendMessage(ticket.summary() + " " + itemSummary);
            });
        });
    }

    private void publish(UUID uid, java.util.Map<Slot, Equipment> equipment) {
        manager.userStore().publishCommitted(uid, cur -> new PetUserData(uid, cur.username(),
                cur.selectedPetId(), cur.preferences(), equipment));
    }
}
