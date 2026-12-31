package com.aether.pets.app.headless;

import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Registers the primary {@code /aetherpets} Brigadier command tree (plus configured aliases and
 * {@code -s} silent prefix) providing 100% headless coverage of all player pet operations.
 */
public final class PetPlayerCommands {

    private final PetCommandSupport support;
    private final PetAdminCommands adminCommands;

    public PetPlayerCommands(PetCommandSupport support, PetAdminCommands adminCommands) {
        this.support = support;
        this.adminCommands = adminCommands;
    }

    /** Registers primary command and all configured aliases with Paper 26.3 Brigadier. */
    public void register(Commands commands) {
        var cmdCfg = support.manager().configHandle().get().core().commands();
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(cmdCfg.primary())
                .requires(AetherBrigadier.requirePermission("aetherpets.use"))
                .executes(ctx -> openDefaultOrHelp(ctx.getSource().getSender()));
        attachSubcommands(root, false);
        LiteralArgumentBuilder<CommandSourceStack> silent = Commands.literal("-s");
        attachSubcommands(silent, true);
        root.then(silent);
        commands.register(root.build(), cmdCfg.description(), cmdCfg.aliases());
    }

    private void attachSubcommands(LiteralArgumentBuilder<CommandSourceStack> node, boolean silent) {
        attachBasicCommands(node, silent);
        attachPreferenceCommands(node, silent);
        attachEquipCommands(node, silent);
        attachActionCommands(node, silent);
        adminCommands.attach(node, silent);
    }

    private void attachBasicCommands(LiteralArgumentBuilder<CommandSourceStack> node, boolean silent) {
        node.then(Commands.literal("menu").executes(ctx -> execOpen(ctx.getSource().getSender(), null, silent)));
        node.then(Commands.literal("open")
                .executes(ctx -> execOpen(ctx.getSource().getSender(), null, silent))
                .then(Commands.argument("view", StringArgumentType.word())
                        .suggests(support.suggestViews())
                        .executes(ctx -> execOpen(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "view"), silent))));
        node.then(Commands.literal("set")
                .then(Commands.argument("pet", ArgumentTypes.namespacedKey())
                        .suggests(support.suggestUnlockedPets())
                        .executes(ctx -> execSet(ctx.getSource().getSender(),
                                PetCommandSupport.keyToToken(ctx.getArgument("pet", NamespacedKey.class)), silent))));
        node.then(Commands.literal("toggle").executes(ctx -> execToggleEnabled(ctx.getSource().getSender(), null, silent)));
        node.then(Commands.literal("show").executes(ctx -> execToggleEnabled(ctx.getSource().getSender(), Boolean.TRUE, silent)));
        node.then(Commands.literal("hide").executes(ctx -> execToggleEnabled(ctx.getSource().getSender(), Boolean.FALSE, silent)));
    }

    private void attachPreferenceCommands(LiteralArgumentBuilder<CommandSourceStack> node, boolean silent) {
        node.then(Commands.literal("rename")
                .requires(AetherBrigadier.requirePermission(PetCommandSupport.PERM_RENAME))
                .then(Commands.literal("clear").executes(ctx -> execRename(ctx.getSource().getSender(), "clear", silent)))
                .then(Commands.argument("name", StringArgumentType.greedyString())
                        .executes(ctx -> execRename(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "name"), silent))));
        node.then(Commands.literal("nametag")
                .requires(AetherBrigadier.requirePermission(PetCommandSupport.PERM_NAMETAG))
                .then(Commands.argument("state", StringArgumentType.word())
                        .suggests(support.suggestToggles())
                        .executes(ctx -> execNametag(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "state"), silent))));
        node.then(Commands.literal("random")
                .requires(AetherBrigadier.requirePermission(PetCommandSupport.PERM_RANDOM))
                .then(Commands.argument("state", StringArgumentType.word())
                        .suggests(support.suggestToggles())
                        .executes(ctx -> execRandom(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "state"), silent))));
        node.then(Commands.literal("hideothers")
                .requires(AetherBrigadier.requirePermission("aetherpets.hideothers"))
                .then(Commands.argument("state", StringArgumentType.word())
                        .suggests(support.suggestToggles())
                        .executes(ctx -> execHideOthers(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "state"), silent))));
        node.then(Commands.literal("mode")
                .then(Commands.argument("mode", StringArgumentType.word())
                        .suggests(support.suggestModes())
                        .executes(ctx -> execMode(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "mode"), silent))));
    }

    private void attachEquipCommands(LiteralArgumentBuilder<CommandSourceStack> node, boolean silent) {
        node.then(Commands.literal("equip")
                .then(Commands.literal("claim").executes(ctx -> ctx.getSource().getSender() instanceof Player p
                        ? support.equipActions().claim(p, silent) : 0))
                .then(Commands.literal("recover").then(Commands.argument("pet", StringArgumentType.greedyString())
                        .executes(ctx -> ctx.getSource().getSender() instanceof Player p
                                && support.equipActions().remove(support.feedback(p, silent), p, StringArgumentType.getString(ctx, "pet"), null) ? 1 : 0)))
                .then(Commands.literal("hand").requires(AetherBrigadier.requirePermission("aetherpets.equip"))
                        .executes(ctx -> execEquipHand(ctx.getSource().getSender(), null, silent))
                        .then(Commands.argument("slot", StringArgumentType.word())
                                .suggests(support.suggestSlots())
                                .executes(ctx -> execEquipHand(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "slot"), silent))))
                .then(Commands.literal("clear")
                        .executes(ctx -> execEquipClear(ctx.getSource().getSender(), null, silent))
                        .then(Commands.argument("slot", StringArgumentType.word())
                                .suggests(support.suggestSlots())
                                .executes(ctx -> execEquipClear(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "slot"), silent)))));
    }

    private void attachActionCommands(LiteralArgumentBuilder<CommandSourceStack> node, boolean silent) {
        node.then(Commands.literal("action")
                .requires(AetherBrigadier.requirePermission("aetherpets.action"))
                .then(Commands.literal("stop").executes(ctx -> execActionStop(ctx.getSource().getSender(), silent)))
                .then(Commands.literal("restore").executes(ctx -> execActionRestore(ctx.getSource().getSender(), silent)))
                .then(Commands.literal("list")
                        .executes(ctx -> adminCommands.execActionList(ctx.getSource().getSender(), null, silent))
                        .then(Commands.argument("target", ArgumentTypes.namespacedKey())
                                .suggests(support.suggestEntities())
                                .executes(ctx -> adminCommands.execActionList(ctx.getSource().getSender(),
                                        PetCommandSupport.keyToToken(ctx.getArgument("target", NamespacedKey.class)), silent))))
                .then(Commands.literal("test")
                        .requires(AetherBrigadier.requirePermission("aetherpets.test"))
                        .then(Commands.argument("entity", ArgumentTypes.namespacedKey())
                                .suggests(support.suggestEntities())
                                .executes(ctx -> support.execActionTest(ctx.getSource().getSender(),
                                        PetCommandSupport.keyToToken(ctx.getArgument("entity", NamespacedKey.class)), "special", silent))
                                .then(Commands.argument("action", StringArgumentType.word())
                                        .suggests(support.suggestActions())
                                        .executes(ctx -> support.execActionTest(
                                                ctx.getSource().getSender(),
                                                PetCommandSupport.keyToToken(ctx.getArgument("entity", NamespacedKey.class)),
                                                StringArgumentType.getString(ctx, "action"),
                                                silent)))))
                .then(Commands.argument("id", StringArgumentType.word())
                        .suggests(support.suggestActions())
                        .executes(ctx -> execActionPlay(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "id"), silent))));
    }

    private int openDefaultOrHelp(CommandSender sender) {
        if (sender instanceof Player p && support.menus().isEnabled()) {
            return support.menus().openDefault(p) ? 1 : 0;
        }
        if (sender.hasPermission("aetherpets.admin")) return adminCommands.showStatus(sender, false);
        support.manager().messages().send(sender, "common.help");
        return 1;
    }

    private int execOpen(CommandSender sender, @Nullable String viewId, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        if (!support.menus().isEnabled()) {
            support.feedback(p, silent).send("pet.menus-disabled");
            return 0;
        }
        String target = viewId != null ? viewId : PetMenuCoordinator.DEFAULT_VIEW;
        if (!support.menus().openView(p, target)) {
            support.feedback(p, silent).send("pet.not-found", TextTags.of("pet", target));
            return 0;
        }
        return 1;
    }

    private int execSet(CommandSender sender, String petId, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        var feedback = support.feedback(p, silent);
        PetDefinition def = support.manager().definition(petId).orElse(null);
        if (def == null) {
            feedback.send("pet.not-found", TextTags.of("pet", petId));
            return 0;
        }
        if (!def.permission().isEmpty() && !p.hasPermission(def.permission())) {
            feedback.send("pet.no-permission", TextTags.of("pet", def.id()));
            return 0;
        }
        support.manager().switchPet(p, def.id()).thenAccept(ok ->
                feedback.result(ok, "pet.switched", TextTags.of("pet", def.id(), "pet_name", def.displayName())));
        return 1;
    }

    private int execToggleEnabled(CommandSender sender, @Nullable Boolean explicit, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        var feedback = support.feedback(p, silent);
        boolean next;
        if (explicit != null) {
            next = explicit;
        } else {
            var data = support.requireOnlineUser(feedback, p);
            if (data == null) return 0;
            next = !data.enabled();
        }
        support.manager().setEnabled(p, next).thenAccept(ok ->
                feedback.result(ok, next ? "pet.enabled" : "pet.disabled"));
        return 1;
    }

    private int execRename(CommandSender sender, String name, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        return p != null && support.applyRename(support.feedback(p, silent), p, name, false) ? 1 : 0;
    }

    private int execNametag(CommandSender sender, String state, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        var feedback = support.feedback(p, silent);
        var data = support.requireOnlineUser(feedback, p);
        if (data == null) return 0;
        Boolean next = PetCommandSupport.parseToggle(state, data.nicknameVisible());
        if (next == null) {
            feedback.send("common.operation-failed");
            return 0;
        }
        support.manager().setNicknameVisible(p, next);
        feedback.send(next ? "pet.nametag-shown" : "pet.nametag-hidden");
        return 1;
    }

    private int execRandom(CommandSender sender, String state, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        var feedback = support.feedback(p, silent);
        var data = support.requireOnlineUser(feedback, p);
        if (data == null) return 0;
        Boolean next = PetCommandSupport.parseToggle(state, data.randomOnRespawn());
        if (next == null) {
            feedback.send("common.operation-failed");
            return 0;
        }
        support.manager().setRandomOnRespawn(p, next);
        feedback.send(next ? "pet.random-enabled" : "pet.random-disabled");
        return 1;
    }

    private int execHideOthers(CommandSender sender, String state, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        var feedback = support.feedback(p, silent);
        var data = support.requireOnlineUser(feedback, p);
        if (data == null) return 0;
        Boolean next = PetCommandSupport.parseToggle(state, data.hideOthers());
        if (next == null) {
            feedback.send("common.operation-failed");
            return 0;
        }
        support.manager().setHideOthers(p, next);
        feedback.send(next ? "pet.hide-others-enabled" : "pet.hide-others-disabled");
        return 1;
    }

    private int execMode(CommandSender sender, String rawMode, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        PetMode next = support.resolveModeInput(rawMode, support.currentMode(p));
        if (next == null) {
            support.feedback(p, silent).send("pet.mode-invalid", TextTags.of("mode", rawMode));
            return 0;
        }
        String modePerm = PetCommandSupport.PERM_MODE + "." + next.id();
        if (!p.hasPermission(PetCommandSupport.PERM_MODE) && !p.hasPermission(modePerm)) {
            support.feedback(p, silent).send("common.no-permission");
            return 0;
        }
        support.manager().setMode(p, next);
        support.feedback(p, silent).send("pet.mode-changed", TextTags.of("mode", support.manager().messages().render("mode." + next.id())));
        return 1;
    }

    private int execEquipHand(CommandSender sender, @Nullable String rawSlot, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        ItemStack hand = p.getInventory().getItemInMainHand();
        EquipmentSlot slot = rawSlot != null ? EntityCapabilityTable.parseEquipmentSlot(rawSlot) : null;
        if (rawSlot != null && slot == null) {
            support.feedback(sender, silent).send("pet.equip-unsupported");
            return 0;
        }
        return support.equipActions().equipItem(support.feedback(p, silent), p, hand, slot) ? 1 : 0;
    }

    private int execEquipClear(CommandSender sender, @Nullable String rawSlot, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        EquipmentSlot slot = rawSlot != null ? EntityCapabilityTable.parseEquipmentSlot(rawSlot) : null;
        if (rawSlot != null && slot == null) {
            support.feedback(sender, silent).send("pet.equip-unsupported");
            return 0;
        }
        return support.equipActions().remove(support.feedback(p, silent), p, null, slot) ? 1 : 0;
    }

    private int execActionPlay(CommandSender sender, String actionId, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        var feedback = support.feedback(p, silent);
        var pet = support.actionTarget(p);
        if (pet == null) {
            feedback.send("pet.no-active");
            return 0;
        }
        pet.playAction(actionId).whenComplete((res, error) -> {
            String key = error != null ? "common.operation-failed" : switch (res) {
                case STARTED -> "action.started";
                case BLOCKED, CANCELLED -> "action.blocked";
                case NOT_FOUND, UNSUPPORTED -> "action.not-found";
                default -> "common.operation-failed";
            };
            feedback.send(key, TextTags.of("action", actionId));
        });
        return 1;
    }

    private int execActionStop(CommandSender sender, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        var feedback = support.feedback(p, silent);
        var pet = support.actionTarget(p);
        if (pet == null) {
            feedback.send("pet.no-active");
            return 0;
        }
        pet.stopAction(PetAction.StopReason.CANCELLED).whenComplete((stopped, failure) ->
                feedback.result(Boolean.TRUE.equals(stopped), "action.stopped"));
        return 1;
    }

    private int execActionRestore(CommandSender sender, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        support.manager().restoreFromPreview(p);
        support.feedback(p, silent).send("action.restored");
        return 1;
    }

}
