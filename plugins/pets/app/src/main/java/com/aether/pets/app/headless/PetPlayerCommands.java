package com.aether.pets.app.headless;

import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.pet.ActivePetImpl;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;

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
                .then(Commands.argument("state", StringArgumentType.word())
                        .suggests(support.suggestToggles())
                        .executes(ctx -> execHideOthers(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "state"), silent))));
        node.then(Commands.literal("mode")
                .requires(AetherBrigadier.requirePermission(PetCommandSupport.PERM_MODE))
                .then(Commands.argument("mode", StringArgumentType.word())
                        .suggests(support.suggestModes())
                        .executes(ctx -> execMode(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "mode"), silent))));
    }

    private void attachEquipCommands(LiteralArgumentBuilder<CommandSourceStack> node, boolean silent) {
        node.then(Commands.literal("equip")
                .then(Commands.literal("hand")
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
                .then(Commands.literal("stop").executes(ctx -> execActionStop(ctx.getSource().getSender(), silent)))
                .then(Commands.literal("restore").executes(ctx -> execActionRestore(ctx.getSource().getSender(), silent)))
                .then(Commands.literal("list")
                        .executes(ctx -> execActionList(ctx.getSource().getSender(), null, silent))
                        .then(Commands.argument("target", ArgumentTypes.namespacedKey())
                                .suggests(support.suggestEntities())
                                .executes(ctx -> execActionList(ctx.getSource().getSender(),
                                        PetCommandSupport.keyToToken(ctx.getArgument("target", NamespacedKey.class)), silent))))
                .then(Commands.literal("test")
                        .requires(AetherBrigadier.requirePermission(PetCommandSupport.PERM_ADMIN))
                        .then(Commands.argument("entity", ArgumentTypes.namespacedKey())
                                .suggests(support.suggestEntities())
                                .executes(ctx -> execActionTest(ctx.getSource().getSender(),
                                        PetCommandSupport.keyToToken(ctx.getArgument("entity", NamespacedKey.class)), "all", silent))
                                .then(Commands.argument("action", StringArgumentType.word())
                                        .suggests(support.suggestActions())
                                        .executes(ctx -> execActionTest(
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
        return adminCommands.showStatus(sender, false);
    }

    private int execOpen(CommandSender sender, @Nullable String viewId, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        if (!support.menus().isEnabled()) {
            support.send(p, silent, "pet.menus-disabled");
            return 0;
        }
        String target = viewId != null ? viewId : PetMenuCoordinator.DEFAULT_VIEW;
        if (!support.menus().openView(p, target)) {
            support.send(p, silent, "pet.not-found", TextTags.of("pet", target));
            return 0;
        }
        return 1;
    }

    private int execSet(CommandSender sender, String petId, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        PetDefinition def = support.manager().definition(petId).orElse(null);
        if (def == null) {
            support.send(p, silent, "pet.not-found", TextTags.of("pet", petId));
            return 0;
        }
        if (!def.permission().isEmpty() && !p.hasPermission(def.permission())) {
            support.send(p, silent, "pet.no-permission", TextTags.of("pet", def.id()));
            return 0;
        }
        support.manager().switchPet(p, def.id());
        support.send(p, silent, "pet.switched", TextTags.of("pet", def.id(), "pet_name", def.displayName()));
        return 1;
    }

    private int execToggleEnabled(CommandSender sender, @Nullable Boolean explicit, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        boolean next = explicit != null ? explicit : !support.currentEnabled(p);
        support.manager().setEnabled(p, next);
        support.send(p, silent, next ? "pet.enabled" : "pet.disabled");
        return 1;
    }

    private int execRename(CommandSender sender, String name, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        return p != null && support.applyRename(p, p, name, false, silent) ? 1 : 0;
    }

    private int execNametag(CommandSender sender, String state, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        Boolean next = PetCommandSupport.parseToggle(state, support.currentNametag(p));
        if (next == null) {
            return 0;
        }
        support.manager().setNicknameVisible(p, next);
        support.send(p, silent, next ? "pet.nametag-shown" : "pet.nametag-hidden");
        return 1;
    }

    private int execRandom(CommandSender sender, String state, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        Boolean next = PetCommandSupport.parseToggle(state, support.currentRandom(p));
        if (next == null) {
            return 0;
        }
        support.manager().setRandomOnRespawn(p, next);
        support.send(p, silent, next ? "pet.random-enabled" : "pet.random-disabled");
        return 1;
    }

    private int execHideOthers(CommandSender sender, String state, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        Boolean next = PetCommandSupport.parseToggle(state, support.currentHideOthers(p));
        if (next == null) {
            return 0;
        }
        support.manager().setHideOthers(p, next);
        support.send(p, silent, next ? "pet.hide-others-enabled" : "pet.hide-others-disabled");
        return 1;
    }

    private int execMode(CommandSender sender, String rawMode, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        PetMode next = support.resolveModeInput(rawMode, support.currentMode(p));
        if (next == null) {
            support.send(p, silent, "pet.mode-invalid", TextTags.of("mode", rawMode));
            return 0;
        }
        String modePerm = PetCommandSupport.PERM_MODE + "." + next.id();
        if (!p.hasPermission(PetCommandSupport.PERM_MODE) && !p.hasPermission(modePerm)) {
            support.send(p, silent, "common.no-permission");
            return 0;
        }
        support.manager().setMode(p, next);
        support.send(p, silent, "pet.mode-changed", TextTags.of("mode", support.localizedMode(next)));
        return 1;
    }

    private int execEquipHand(CommandSender sender, @Nullable String rawSlot, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        ItemStack hand = p.getInventory().getItemInMainHand();
        EquipmentSlot slot = rawSlot != null ? support.parseSlot(rawSlot) : null;
        return support.equipActions().equipItem(p, p, hand, slot, true, silent) ? 1 : 0;
    }

    private int execEquipClear(CommandSender sender, @Nullable String rawSlot, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        EquipmentSlot slot = rawSlot != null ? support.parseSlot(rawSlot) : null;
        return support.equipActions().clearEquipment(p, p, slot, silent) ? 1 : 0;
    }

    private int execActionPlay(CommandSender sender, String actionId, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        ActivePetImpl pet = support.manager().livePet(p.getUniqueId());
        if (pet == null) {
            support.send(p, silent, "pet.no-active");
            return 0;
        }
        PetAction.Result res = pet.playAction(actionId);
        return switch (res) {
            case STARTED -> {
                support.send(p, silent, "action.started", TextTags.of("action", actionId));
                yield 1;
            }
            case BLOCKED -> {
                support.send(p, silent, "action.blocked", TextTags.of("action", actionId));
                yield 0;
            }
            case NOT_FOUND, UNSUPPORTED -> {
                support.send(p, silent, "action.not-found", TextTags.of("action", actionId));
                yield 0;
            }
        };
    }

    private int execActionStop(CommandSender sender, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        ActivePetImpl pet = support.manager().livePet(p.getUniqueId());
        if (pet == null) {
            support.send(p, silent, "pet.no-active");
            return 0;
        }
        pet.stopAction(PetAction.StopReason.CANCELLED);
        support.send(p, silent, "action.stopped");
        return 1;
    }

    private int execActionRestore(CommandSender sender, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        support.manager().restoreFromPreview(p);
        support.send(p, silent, "action.restored");
        return 1;
    }

    private int execActionList(CommandSender sender, @Nullable String targetArg, boolean silent) {
        EntityType type = resolveListTarget(sender, targetArg);
        if (type == null) {
            support.send(sender, silent, "action.test-unsupported", TextTags.of("entity", targetArg != null ? targetArg : "none"));
            return 0;
        }
        var lists = support.manager().actionCoordinator().actionsForEntity(type);
        String arch = com.aether.pets.app.appearance.EntityCapabilityTable.archetype(type).name();
        support.send(sender, silent, "action.list-header", TextTags.of("entity", type.name(), "archetype", arch));
        support.send(sender, silent, "action.list-line", TextTags.of("label", "Species", "items", joinOrNone(lists.speciesActions())));
        support.send(sender, silent, "action.list-line", TextTags.of("label", "General", "items", joinOrNone(lists.generalActions())));
        support.send(sender, silent, "action.list-footer");
        return 1;
    }

    private int execActionTest(CommandSender sender, String entityRaw, String actionOrAll, boolean silent) {
        Player p = support.requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        var spec = PetCommandSupport.parseEntitySpec(entityRaw);
        if (spec == null || !spec.type().isSpawnable()) {
            support.send(p, silent, "action.test-unsupported", TextTags.of("entity", entityRaw));
            return 0;
        }
        int count = support.manager().previewController().startPreview(p, spec.type(), spec.baby(), actionOrAll);
        if ("all".equalsIgnoreCase(actionOrAll)) {
            support.send(p, silent, "action.test-showcase",
                    TextTags.of("entity", spec.type().name(), "count", Integer.toString(count)));
        } else {
            String cmd = support.manager().configHandle().get().core().commands().primary();
            support.send(p, silent, "action.test-started",
                    TextTags.of("entity", spec.type().name(), "action", actionOrAll, "command", cmd));
        }
        return 1;
    }

    private @Nullable EntityType resolveListTarget(CommandSender sender, @Nullable String targetArg) {
        if (targetArg != null) {
            var spec = PetCommandSupport.parseEntitySpec(targetArg);
            return spec != null ? spec.type() : null;
        }
        if (sender instanceof Player p) {
            EntityType prev = support.manager().previewController().previewEntityType(p.getUniqueId());
            if (prev != null) {
                return prev;
            }
            var active = support.manager().activePet(p.getUniqueId()).orElse(null);
            if (active != null) {
                return active.definition().appearance().entityType();
            }
        }
        return null;
    }

    private static String joinOrNone(List<String> items) {
        return items.isEmpty() ? "-" : String.join(", ", items);
    }
}
