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
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

/**
 * Console-safe {@code admin} target mutations and server ops subcommands ({@code list},
 * {@code info}, {@code save}, {@code reload}, {@code debug}, {@code status}).
 */
public final class PetAdminCommands {

    private final PetCommandSupport support;

    public PetAdminCommands(PetCommandSupport support) {
        this.support = support;
    }

    void attach(LiteralArgumentBuilder<CommandSourceStack> root, boolean silent) {
        LiteralArgumentBuilder<CommandSourceStack> admin = Commands.literal("admin")
                .requires(AetherBrigadier.requirePermission(PetCommandSupport.PERM_ADMIN));
        attachTargetOps(admin, silent);
        root.then(admin);
        attachOps(root, silent);
    }

    private void attachTargetOps(LiteralArgumentBuilder<CommandSourceStack> admin, boolean silent) {
        attachTargetLifecycleOps(admin, silent);
        attachTargetPreferenceOps(admin, silent);
    }

    private void attachTargetLifecycleOps(LiteralArgumentBuilder<CommandSourceStack> admin, boolean silent) {
        admin.then(Commands.literal("set")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("pet", ArgumentTypes.namespacedKey()).suggests(support.suggestAllPets())
                                .executes(ctx -> adminSet(ctx.getSource().getSender(),
                                        StringArgumentType.getString(ctx, "player"),
                                        PetCommandSupport.keyToToken(ctx.getArgument("pet", NamespacedKey.class)), silent)))));
        admin.then(Commands.literal("show")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .executes(ctx -> adminToggleEnabled(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"), Boolean.TRUE, silent))));
        admin.then(Commands.literal("hide")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .executes(ctx -> adminToggleEnabled(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"), Boolean.FALSE, silent))));
        admin.then(Commands.literal("toggle")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .executes(ctx -> adminToggleEnabled(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"), null, silent))));
        admin.then(Commands.literal("rename")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("name", StringArgumentType.greedyString())
                                .executes(ctx -> adminRename(ctx.getSource().getSender(),
                                        StringArgumentType.getString(ctx, "player"),
                                        StringArgumentType.getString(ctx, "name"), silent)))));
    }

    private void attachTargetPreferenceOps(LiteralArgumentBuilder<CommandSourceStack> admin, boolean silent) {
        admin.then(Commands.literal("nametag")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("state", StringArgumentType.word()).suggests(support.suggestToggles())
                                .executes(ctx -> adminFlag(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"),
                                        "nametag", StringArgumentType.getString(ctx, "state"), silent)))));
        admin.then(Commands.literal("random")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("state", StringArgumentType.word()).suggests(support.suggestToggles())
                                .executes(ctx -> adminFlag(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"),
                                        "random", StringArgumentType.getString(ctx, "state"), silent)))));
        admin.then(Commands.literal("hideothers")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("state", StringArgumentType.word()).suggests(support.suggestToggles())
                                .executes(ctx -> adminFlag(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"),
                                        "hideothers", StringArgumentType.getString(ctx, "state"), silent)))));
        admin.then(Commands.literal("mode")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("mode", StringArgumentType.word()).suggests(support.suggestModes())
                                .executes(ctx -> adminMode(ctx.getSource().getSender(),
                                        StringArgumentType.getString(ctx, "player"),
                                        StringArgumentType.getString(ctx, "mode"), silent)))));
        admin.then(Commands.literal("equip")
                .then(Commands.literal("clear")
                        .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                                .executes(ctx -> adminEquipClear(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"), null, silent))
                                .then(Commands.argument("slot", StringArgumentType.word()).suggests(support.suggestSlots())
                                        .executes(ctx -> adminEquipClear(ctx.getSource().getSender(),
                                                StringArgumentType.getString(ctx, "player"),
                                                StringArgumentType.getString(ctx, "slot"), silent))))));
        admin.then(Commands.literal("action")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("id", StringArgumentType.word()).suggests(support.suggestActions())
                                .executes(ctx -> adminAction(ctx.getSource().getSender(),
                                        StringArgumentType.getString(ctx, "player"),
                                        StringArgumentType.getString(ctx, "id"), silent)))));
    }

    private void attachOps(LiteralArgumentBuilder<CommandSourceStack> root, boolean silent) {
        var req = AetherBrigadier.requirePermission(PetCommandSupport.PERM_ADMIN);
        root.then(Commands.literal("list").requires(req).executes(ctx -> listPets(ctx.getSource().getSender(), silent)));
        root.then(Commands.literal("info").requires(req)
                .then(Commands.argument("pet", ArgumentTypes.namespacedKey()).suggests(support.suggestAllPets())
                        .executes(ctx -> showInfo(ctx.getSource().getSender(),
                                PetCommandSupport.keyToToken(ctx.getArgument("pet", NamespacedKey.class)), silent))));
        root.then(Commands.literal("save").requires(req).executes(ctx -> flushSave(ctx.getSource().getSender(), silent)));
        root.then(Commands.literal("reload").requires(req).executes(ctx -> reloadAll(ctx.getSource().getSender(), silent)));
        root.then(Commands.literal("debug").requires(req).executes(ctx -> showStatus(ctx.getSource().getSender(), silent)));
        root.then(Commands.literal("status").requires(req).executes(ctx -> showStatus(ctx.getSource().getSender(), silent)));
    }

    private int adminSet(CommandSender sender, String targetName, String petId, boolean silent) {
        Player target = support.findOnlineTarget(sender, targetName, silent);
        if (target == null) {
            return 0;
        }
        PetDefinition def = support.manager().definition(petId).orElse(null);
        if (def == null) {
            support.send(sender, silent, "pet.not-found", TextTags.of("pet", petId));
            return 0;
        }
        support.manager().switchPet(target, def.id());
        support.send(sender, silent, "admin.target-updated", TextTags.of("player", target.getName(), "detail", "pet=" + def.id()));
        return 1;
    }

    private int adminToggleEnabled(CommandSender sender, String targetName, @Nullable Boolean explicit, boolean silent) {
        Player target = support.findOnlineTarget(sender, targetName, silent);
        if (target == null) {
            return 0;
        }
        boolean next = explicit != null ? explicit : !support.currentEnabled(target);
        support.manager().setEnabled(target, next);
        support.send(sender, silent, "admin.target-updated", TextTags.of("player", target.getName(), "detail", "enabled=" + next));
        return 1;
    }

    private int adminRename(CommandSender sender, String targetName, String rawName, boolean silent) {
        Player target = support.findOnlineTarget(sender, targetName, silent);
        return target != null && support.applyRename(sender, target, rawName, true, silent) ? 1 : 0;
    }

    private int adminFlag(CommandSender sender, String targetName, String flag, String state, boolean silent) {
        Player target = support.findOnlineTarget(sender, targetName, silent);
        if (target == null) {
            return 0;
        }
        boolean cur = switch (flag) {
            case "nametag" -> support.currentNametag(target);
            case "random" -> support.currentRandom(target);
            default -> support.currentHideOthers(target);
        };
        Boolean next = PetCommandSupport.parseToggle(state, cur);
        if (next == null) {
            return 0;
        }
        switch (flag) {
            case "nametag" -> support.manager().setNicknameVisible(target, next);
            case "random" -> support.manager().setRandomOnRespawn(target, next);
            default -> support.manager().setHideOthers(target, next);
        }
        support.send(sender, silent, "admin.target-updated", TextTags.of("player", target.getName(), "detail", flag + "=" + next));
        return 1;
    }

    private int adminMode(CommandSender sender, String targetName, String rawMode, boolean silent) {
        Player target = support.findOnlineTarget(sender, targetName, silent);
        if (target == null) {
            return 0;
        }
        PetMode next = support.resolveModeInput(rawMode, support.currentMode(target));
        if (next == null) {
            support.send(sender, silent, "pet.mode-invalid", TextTags.of("mode", rawMode));
            return 0;
        }
        support.manager().setMode(target, next);
        support.send(sender, silent, "admin.target-updated", TextTags.of("player", target.getName(), "detail", "mode=" + next.id()));
        return 1;
    }

    private int adminEquipClear(CommandSender sender, String targetName, @Nullable String rawSlot, boolean silent) {
        Player target = support.findOnlineTarget(sender, targetName, silent);
        if (target == null) {
            return 0;
        }
        EquipmentSlot slot = rawSlot != null ? support.parseSlot(rawSlot) : null;
        return support.equipActions().clearEquipment(sender, target, slot, silent) ? 1 : 0;
    }

    private int adminAction(CommandSender sender, String targetName, String actionId, boolean silent) {
        Player target = support.findOnlineTarget(sender, targetName, silent);
        if (target == null) {
            return 0;
        }
        ActivePetImpl pet = support.manager().livePet(target.getUniqueId());
        if (pet == null) {
            support.send(sender, silent, "pet.no-active");
            return 0;
        }
        if ("stop".equalsIgnoreCase(actionId)) {
            pet.stopAction(PetAction.StopReason.CANCELLED);
            support.send(sender, silent, "admin.target-updated", TextTags.of("player", target.getName(), "detail", "action=stop"));
            return 1;
        }
        PetAction.Result res = pet.playAction(actionId);
        support.send(sender, silent, "admin.target-updated",
                TextTags.of("player", target.getName(), "detail", "action=" + actionId + " (" + res.name() + ")"));
        return res == PetAction.Result.STARTED ? 1 : 0;
    }

    private int listPets(CommandSender sender, boolean silent) {
        var defs = support.manager().definitions();
        support.send(sender, silent, "list.header", TextTags.of("count", Integer.toString(defs.size())));
        for (PetDefinition def : defs) {
            support.send(sender, silent, "list.entry", TextTags.of(
                    "id", def.id(), "entity", def.appearance().entityType().name(), "display", def.displayName()));
        }
        return 1;
    }

    private int showInfo(CommandSender sender, String petId, boolean silent) {
        PetDefinition def = support.manager().definition(petId).orElse(null);
        if (def == null) {
            support.send(sender, silent, "pet.not-found", TextTags.of("pet", petId));
            return 0;
        }
        support.send(sender, silent, "info.header", TextTags.of("id", def.id()));
        support.send(sender, silent, "info.line", TextTags.of("key", "entity", "value", def.appearance().entityType().name()));
        support.send(sender, silent, "info.line", TextTags.of("key", "permission", "value", def.permission()));
        support.send(sender, silent, "info.line", TextTags.of("key", "scale", "value", Double.toString(def.visual().scale())));
        support.send(sender, silent, "info.footer");
        return 1;
    }

    private int flushSave(CommandSender sender, boolean silent) {
        support.send(sender, silent, "common.save-started");
        support.manager().userStore().flushAsync().thenAccept(count ->
                support.send(sender, silent, "common.save-finished", TextTags.of("count", Integer.toString(count))));
        return 1;
    }

    private int reloadAll(CommandSender sender, boolean silent) {
        support.manager().plugin().reloadComponentsAsync().thenAccept(report -> {
            support.menus().onConfigReloaded();
            boolean ok = report instanceof com.aether.core.kernel.ReloadReport.Success;
            support.send(sender, silent, ok ? "common.reload-success" : "common.reload-partial-failure",
                    TextTags.of("count", Integer.toString(support.manager().definitions().size())));
        });
        return 1;
    }

    int showStatus(CommandSender sender, boolean silent) {
        support.send(sender, silent, "debug.header");
        support.send(sender, silent, "debug.summary", TextTags.of(
                "active_pets", Integer.toString(support.manager().activePets().size()),
                "tracked_players", Integer.toString(support.manager().userStore().onlineCount()),
                "definitions", Integer.toString(support.manager().definitions().size())
        ));
        support.send(sender, silent, "debug.footer");
        return 1;
    }
}
