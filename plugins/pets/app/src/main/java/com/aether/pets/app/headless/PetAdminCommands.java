package com.aether.pets.app.headless;

import com.aether.core.kernel.ReloadReport;
import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetMode;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;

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
        admin.then(Commands.literal("transfers")
                .executes(ctx -> support.equipActions().audit(ctx.getSource().getSender(), "list"))
                .then(Commands.argument("operation", StringArgumentType.greedyString())
                        .executes(ctx -> support.equipActions().audit(ctx.getSource().getSender(),
                                StringArgumentType.getString(ctx, "operation")))));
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
        attachModeAndEquipment(admin, silent);
    }

    private void attachModeAndEquipment(LiteralArgumentBuilder<CommandSourceStack> admin, boolean silent) {
        admin.then(Commands.literal("mode")
                .then(Commands.argument("player", StringArgumentType.word()).suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("mode", StringArgumentType.word()).suggests(support.suggestModes())
                                .executes(ctx -> adminMode(ctx.getSource().getSender(),
                                        StringArgumentType.getString(ctx, "player"),
                                        StringArgumentType.getString(ctx, "mode"), silent)))));
        admin.then(Commands.literal("equip")
                .then(Commands.literal("recover").then(Commands.argument("player", StringArgumentType.word())
                        .suggests(AetherBrigadier.suggestOnlinePlayers())
                        .then(Commands.argument("pet", StringArgumentType.greedyString())
                                .executes(ctx -> support.onTarget(ctx.getSource().getSender(),
                                        StringArgumentType.getString(ctx, "player"), silent, (target, feedback) ->
                                                support.equipActions().remove(feedback, target,
                                                        StringArgumentType.getString(ctx, "pet"), null))))))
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
        root.then(Commands.literal("list").requires(AetherBrigadier.requirePermission("aetherpets.list")).executes(ctx -> listPets(ctx.getSource().getSender(), silent)));
        root.then(Commands.literal("info").requires(AetherBrigadier.requirePermission("aetherpets.info"))
                .then(Commands.argument("pet", ArgumentTypes.namespacedKey()).suggests(support.suggestAllPets())
                        .executes(ctx -> showInfo(ctx.getSource().getSender(),
                                PetCommandSupport.keyToToken(ctx.getArgument("pet", NamespacedKey.class)), silent))));
        root.then(Commands.literal("save").requires(AetherBrigadier.requirePermission("aetherpets.save")).executes(ctx -> flushSave(ctx.getSource().getSender(), silent)));
        root.then(Commands.literal("reload").requires(AetherBrigadier.requirePermission("aetherpets.reload")).executes(ctx -> reloadAll(ctx.getSource().getSender(), silent)));
        root.then(Commands.literal("debug").requires(AetherBrigadier.requirePermission("aetherpets.debug")).executes(ctx -> showStatus(ctx.getSource().getSender(), silent)));
        root.then(Commands.literal("status").requires(AetherBrigadier.requirePermission("aetherpets.status")).executes(ctx -> showStatus(ctx.getSource().getSender(), silent)));
    }

    private int adminSet(CommandSender sender, String targetName, String petId, boolean silent) {
        var feedback = support.feedback(sender, silent);
        Player target = support.findOnlineTarget(sender, targetName, silent);
        if (target == null) {
            return 0;
        }
        PetDefinition def = support.manager().definition(petId).orElse(null);
        if (def == null) {
            feedback.send("pet.not-found", TextTags.of("pet", petId));
            return 0;
        }
        support.manager().switchPet(target, def.id()).thenAccept(ok ->
                feedback.result(ok, "admin.target-updated", TextTags.of("player", target.getName(), "detail", "pet=" + def.id())));
        return 1;
    }

    private int adminToggleEnabled(CommandSender sender, String targetName, @Nullable Boolean explicit, boolean silent) {
        return support.onTarget(sender, targetName, silent, (target, feedback) -> {
            boolean next;
            if (explicit != null) {
                next = explicit;
            } else {
                var data = support.requireOnlineUser(feedback, target);
                if (data == null) return;
                next = !data.enabled();
            }
            support.manager().setEnabled(target, next).thenAccept(ok ->
                    feedback.result(ok, "admin.target-updated", TextTags.of("player", targetName, "detail", "enabled=" + next)));
        });
    }

    private int adminRename(CommandSender sender, String targetName, String rawName, boolean silent) {
        return support.onTarget(sender, targetName, silent, (target, feedback) ->
                support.applyRename(feedback, target, rawName, true));
    }

    private int adminFlag(CommandSender sender, String targetName, String flag, String state, boolean silent) {
        return support.onTarget(sender, targetName, silent, (target, feedback) -> {
            var data = support.requireOnlineUser(feedback, target);
            if (data == null) return;
            boolean cur = switch (flag) {
                case "nametag" -> data.nicknameVisible();
                case "random" -> data.randomOnRespawn();
                default -> data.hideOthers();
            };
            Boolean next = PetCommandSupport.parseToggle(state, cur);
            if (next == null) {
                feedback.send("common.operation-failed");
                return;
            }
            switch (flag) {
                case "nametag" -> support.manager().setNicknameVisible(target, next);
                case "random" -> support.manager().setRandomOnRespawn(target, next);
                default -> support.manager().setHideOthers(target, next);
            }
            feedback.send("admin.target-updated", TextTags.of("player", targetName, "detail", flag + "=" + next));
        });
    }

    private int adminMode(CommandSender sender, String targetName, String rawMode, boolean silent) {
        return support.onTarget(sender, targetName, silent, (target, feedback) -> {
            PetMode next = support.resolveModeInput(rawMode, support.currentMode(target));
            if (next == null) {
                feedback.send("pet.mode-invalid", TextTags.of("mode", rawMode));
                return;
            }
            support.manager().setMode(target, next);
            feedback.send("admin.target-updated", TextTags.of("player", targetName, "detail", "mode=" + next.id()));
        });
    }

    private int adminEquipClear(CommandSender sender, String targetName, @Nullable String rawSlot, boolean silent) {
        EquipmentSlot slot = rawSlot == null ? null : support.parseSlot(rawSlot);
        if (rawSlot != null && slot == null) {
            support.feedback(sender, silent).send("pet.equip-unsupported");
            return 0;
        }
        return support.onTarget(sender, targetName, silent, (target, reply) ->
                support.equipActions().remove(reply, target, null, slot));
    }

    private int adminAction(CommandSender sender, String targetName, String actionId, boolean silent) {
        var feedback = support.feedback(sender, silent);
        Player target = support.findOnlineTarget(sender, targetName, silent);
        if (target == null) {
            return 0;
        }
        var pet = support.actionTarget(target);
        if (pet == null) {
            feedback.send("pet.no-active");
            return 0;
        }
        if ("stop".equalsIgnoreCase(actionId)) {
            pet.stopAction(PetAction.StopReason.CANCELLED).whenComplete((stopped, failure) ->
                    feedback.result(Boolean.TRUE.equals(stopped), "admin.target-updated",
                            TextTags.of("player", targetName, "detail", "action=stop")));
            return 1;
        }
        pet.playAction(actionId).whenComplete((res, error) ->
                feedback.result(error == null && res == PetAction.Result.STARTED, "admin.target-updated",
                        TextTags.of("player", targetName, "detail", "action=" + actionId + " (" + res + ")")));
        return 1;
    }

    private int listPets(CommandSender sender, boolean silent) {
        var feedback = support.feedback(sender, silent);
        var defs = support.manager().definitions();
        feedback.send("list.header", TextTags.of("count", Integer.toString(defs.size())));
        for (PetDefinition def : defs) {
            feedback.send("list.entry", TextTags.of(
                    "id", def.id(), "entity", Component.translatable(def.appearance().entityType().translationKey()), "display", def.displayName()));
        }
        return 1;
    }

    private int showInfo(CommandSender sender, String petId, boolean silent) {
        var feedback = support.feedback(sender, silent);
        PetDefinition def = support.manager().definition(petId).orElse(null);
        if (def == null) {
            feedback.send("pet.not-found", TextTags.of("pet", petId));
            return 0;
        }
        feedback.send("info.header", TextTags.of("id", def.id()));
        feedback.send("info.line", TextTags.of("key", "entity", "value", Component.translatable(def.appearance().entityType().translationKey())));
        feedback.send("info.line", TextTags.of("key", "permission", "value", def.permission()));
        feedback.send("info.line", TextTags.of("key", "scale", "value", Double.toString(def.visual().scale())));
        feedback.send("info.line", TextTags.of("key", "type", "value", def.appearance().type()));
        if (!def.appearance().properties().isEmpty()) {
            feedback.send("info.line", TextTags.of("key", "properties", "value", def.appearance().properties().toString()));
        }
        var lists = support.manager().actionCoordinator().actionsForEntity(def.appearance().entityType());
        feedback.send("info.line", TextTags.of("key", "actions",
                "value", "species=" + lists.speciesActions().size() + ", general=" + lists.generalActions().size()));
        feedback.send("info.footer");
        return 1;
    }

    private int flushSave(CommandSender sender, boolean silent) {
        var feedback = support.feedback(sender, silent);
        feedback.send("common.save-started");
        support.manager().userStore().flushAsync().whenComplete((count, error) ->
                feedback.result(error == null, "common.save-finished", TextTags.of("count", String.valueOf(count))));
        return 1;
    }

    private int reloadAll(CommandSender sender, boolean silent) {
        var manager = support.manager();
        var reply = manager.plugin().scheduler().replyTo(sender);
        manager.plugin().reloadComponentsAsync().whenComplete((report, error) -> {
            if (error != null) manager.plugin().getSLF4JLogger().error("Pet reload failed", error);
            if (silent) return;
            var messages = manager.messages();
            var out = Component.text();
            if (report instanceof ReloadReport.Failure failure) {
                out.append(messages.render("info.line", TextTags.of("key", failure.phase(),
                        "value", String.join(" | ", failure.errors())))).appendNewline();
            }
            boolean ok = error == null && report instanceof ReloadReport.Success;
            reply.accept(out.append(messages.render(ok ? "common.reload-success" : "common.reload-partial-failure",
                    TextTags.of("count", Integer.toString(manager.definitions().size())))).build());
        });
        return 1;
    }

    int showStatus(CommandSender sender, boolean silent) {
        if (silent) return 1;
        var manager = support.manager();
        var messages = manager.messages();
        var reply = manager.plugin().scheduler().replyTo(sender);
        var out = Component.text().append(messages.render("debug.header"))
                .appendNewline().append(messages.render("debug.summary", TextTags.of(
                        "active_pets", Integer.toString(manager.activeCount()),
                        "tracked_players", Integer.toString(manager.userStore().onlineCount()),
                        "definitions", Integer.toString(manager.definitions().size()))))
                .appendNewline().append(Component.text(manager.diagnostics()));
        manager.sampleDiagnostics().thenAccept(sample -> {
            sample.forEach((pet, state) -> out.appendNewline().append(messages.render("info.line",
                    TextTags.of("key", pet.ownerUuid() + "/" + pet.definition().id(),
                            "value", state.display() + " " + state.navigation() + " viewers=" + state.observers().size()))));
            reply.accept(out.appendNewline().append(messages.render("debug.footer")).build());
        });
        return 1;
    }

    int execActionList(CommandSender sender, @Nullable String targetArg, boolean silent) {
        var feedback = support.feedback(sender, silent);
        EntityType type = resolveListTarget(sender, targetArg);
        if (type == null) {
            feedback.send("action.test-unsupported", TextTags.of("entity", targetArg != null ? targetArg : "none"));
            return 0;
        }
        var lists = support.manager().actionCoordinator().actionsForEntity(type);
        String arch = com.aether.pets.app.appearance.EntityCapabilityTable.archetype(type).name();
        feedback.send("action.list-header", TextTags.of("entity", type.name(), "archetype", arch));
        if (!silent) {
            actionRows(sender, "action.species", lists.speciesActions());
            actionRows(sender, "action.general", lists.generalActions());
        }
        feedback.send("action.list-footer");
        return 1;
    }

    private void actionRows(CommandSender sender, String key, List<String> ids) {
        if (ids.isEmpty()) return;
        var manager = support.manager();
        String root = "/" + manager.configHandle().get().core().commands().primary() + " action ";
        var line = Component.text().append(manager.messages().render(key));
        for (String id : ids) {
            var action = manager.actionCoordinator().catalog().find(id);
            var button = Component.text(" [" + id + "]").clickEvent(ClickEvent.runCommand(root + id));
            if (action != null) {
                var category = manager.messages().render("action.categories." + action.category().name().toLowerCase(Locale.ROOT));
                button = button.hoverEvent(category.appendSpace().append(action.description()));
            }
            line.append(button);
        }
        sender.sendMessage(line.build());
    }
    private @Nullable EntityType resolveListTarget(CommandSender sender, @Nullable String targetArg) {
        if (targetArg != null) {
            var template = support.manager().catalog().find(targetArg);
            if (template != null) return template.definition().appearance().entityType();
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
}
