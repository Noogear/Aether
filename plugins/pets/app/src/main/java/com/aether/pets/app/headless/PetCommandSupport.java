package com.aether.pets.app.headless;

import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.TextTags;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.appearance.PetTemplateLoader;
import com.aether.pets.app.pet.PetEquipmentController;
import com.aether.pets.app.pet.PetManagerImpl;
import com.aether.pets.app.pet.PetNametagController;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

/**
 * Shared Brigadier argument helpers, command results, mode/toggle parsing,
 * nickname validation, and contextual tab-completion providers for {@code AetherPets}.
 */
public record PetCommandSupport(PetManagerImpl manager, PetMenuCoordinator menus, PetEquipmentActions equipActions) {

    public static final String PERM_ADMIN = "aetherpets.admin";
    public static final String PERM_RENAME = "aetherpets.rename";
    public static final String PERM_NAMETAG = "aetherpets.nametag";
    public static final String PERM_RANDOM = "aetherpets.random";
    public static final String PERM_MODE = "aetherpets.mode";

    private static final String RENAME_COOLDOWN_KEY = "aetherpets:rename";
    private static final List<String> MODE_SUGGESTIONS = List.of("hover", "shoulder", "head", "cycle");
    private static final List<String> TOGGLE_SUGGESTIONS = List.of("on", "off", "toggle");
    private static final List<String> SLOT_SUGGESTIONS = List.of(
            "main-hand", "off-hand", "helmet", "chestplate", "leggings", "boots", "body", "saddle"
    );
    private static final List<String> SPAWNABLE_ENTITIES = buildSpawnableEntities();

    record Feedback(MessageBundle messages, CommandSender sender, Executor dispatch, boolean silent) {
        Feedback(PetManagerImpl manager, CommandSender sender, boolean silent) {
            this(manager.messages(), sender, manager.plugin().scheduler().replies(sender), silent);
        }

        void send(String key, TagResolver... tags) {
            if (!silent) dispatch.execute(() -> messages.send(sender, key, tags));
        }

        void result(boolean ok, String key, TagResolver... tags) {
            if (ok) send(key, tags);
            else send("common.operation-failed");
        }
    }

    Feedback feedback(CommandSender sender, boolean silent) {
        return new Feedback(manager, sender, silent);
    }

    @Nullable Player requirePlayer(CommandSender sender, boolean silent) {
        if (sender instanceof Player player) {
            return player;
        }
        feedback(sender, silent).send("common.player-only");
        return null;
    }

    @Nullable Player findOnlineTarget(CommandSender sender, String name, boolean silent) {
        Player target = Bukkit.getPlayerExact(name);
        if (target == null) {
            feedback(sender, silent).send("common.invalid-player", TextTags.of("player", name));
        }
        return target;
    }

    boolean applyRename(Feedback feedback, Player target, String rawName, boolean adminBypass) {
        if ("clear".equalsIgnoreCase(rawName.trim())) {
            manager.setNickname(target, null);
            feedback.send("pet.rename-cleared");
            return true;
        }
        var nickCfg = manager.configHandle().get().core().nickname();
        if (!adminBypass && rawName.indexOf('<') >= 0
                && (!nickCfg.allowMiniMessage() || !target.hasPermission("aetherpets.rename.color"))) {
            feedback.send("common.no-permission");
            return false;
        }
        if (!adminBypass && nickCfg.cooldownSeconds() > 0) {
            long remMs = manager.cooldowns().remainingMillis(target.getUniqueId(), RENAME_COOLDOWN_KEY);
            if (remMs > 0L) {
                feedback.send("pet.rename-cooldown", TextTags.of("seconds", Long.toString((remMs + 999L) / 1_000L)));
                return false;
            }
        }
        if (!adminBypass) {
            var res = PetNametagController.validateNickname(rawName, nickCfg);
            if (res instanceof PetNametagController.NicknameValidation.Invalid inv) {
                sendRenameError(feedback, inv.reason(), nickCfg.minLength(), nickCfg.maxLength());
                return false;
            }
            if (nickCfg.cooldownSeconds() > 0) {
                manager.cooldowns().tryAcquire(target.getUniqueId(), RENAME_COOLDOWN_KEY, Duration.ofSeconds(nickCfg.cooldownSeconds()));
            }
        }
        manager.setNickname(target, rawName.trim());
        feedback.send("pet.renamed", TextTags.of("nickname", rawName.trim()));
        return true;
    }

    private void sendRenameError(
            Feedback feedback, String reason, int min, int max
    ) {
        if ("VISIBLE_TOO_SHORT".equals(reason)) {
            feedback.send("pet.rename-too-short", TextTags.of("min", Integer.toString(min)));
        } else if ("VISIBLE_TOO_LONG".equals(reason) || "RAW_TOO_LONG".equals(reason)) {
            feedback.send("pet.rename-too-long", TextTags.of("max", Integer.toString(max)));
        } else if ("BLOCKED_WORD".equals(reason)) {
            feedback.send("pet.rename-blocked-word");
        } else {
            feedback.send("pet.rename-invalid-chars");
        }
    }

    @Nullable PetMode resolveModeInput(String raw, PetMode current) {
        if ("cycle".equalsIgnoreCase(raw)) {
            return current.cycle();
        }
        return PetMode.parse(raw);
    }

    private static final Map<String, Boolean> TOGGLE_TOKENS = Map.ofEntries(
            Map.entry("on", Boolean.TRUE),
            Map.entry("true", Boolean.TRUE),
            Map.entry("enable", Boolean.TRUE),
            Map.entry("enabled", Boolean.TRUE),
            Map.entry("show", Boolean.TRUE),
            Map.entry("off", Boolean.FALSE),
            Map.entry("false", Boolean.FALSE),
            Map.entry("disable", Boolean.FALSE),
            Map.entry("disabled", Boolean.FALSE),
            Map.entry("hide", Boolean.FALSE)
    );

    public static @Nullable Boolean parseToggle(String raw, boolean current) {
        String lower = raw.toLowerCase(Locale.ROOT);
        if ("toggle".equals(lower)) {
            return !current;
        }
        return TOGGLE_TOKENS.get(lower);
    }

    @Nullable PetUserData requireOnlineUser(Feedback feedback, Player target) {
        PetUserData data = manager.userStore().getOnline(target.getUniqueId());
        if (data == null) {
            feedback.send("common.operation-failed");
        }
        return data;
    }

    PetMode currentMode(Player target) {
        return manager.effectiveMode(target.getUniqueId());
    }

    /** Converts a Brigadier {@link NamespacedKey} back to a bare key for default-namespace inputs. */
    static String keyToToken(NamespacedKey key) {
        return NamespacedKey.MINECRAFT.equals(key.namespace()) ? key.getKey() : key.asString();
    }

    /** Parses {@code "<entity>"} or {@code "<entity>:baby"} into an {@link EntityType} pair. */
    public static @Nullable EntitySpec parseEntitySpec(String raw) {
        boolean baby = false;
        String name = raw.trim();
        int colon = name.lastIndexOf(':');
        if (colon > 0 && "baby".equalsIgnoreCase(name.substring(colon + 1))) {
            baby = true;
            name = name.substring(0, colon);
        }
        EntityType type = PetTemplateLoader.resolveEntityType(name);
        return type != null ? new EntitySpec(type, baby) : null;
    }

    /** Parsed entity type and optional baby flag from {@code <entity>[:baby]}. */
    public record EntitySpec(EntityType type, boolean baby) {}

    SuggestionProvider<CommandSourceStack> suggestUnlockedPets() {
        return AetherBrigadier.suggestStrings(ctx -> {
            if (ctx.getSource().getSender() instanceof Player p) {
                List<PetDefinition> unlocked = manager.unlockedDefinitions(p);
                List<String> ids = new ArrayList<>(unlocked.size());
                for (PetDefinition def : unlocked) {
                    ids.add(def.id());
                }
                return ids;
            }
            return allPetIds();
        });
    }

    SuggestionProvider<CommandSourceStack> suggestAllPets() {
        return AetherBrigadier.suggestStrings(this::allPetIds);
    }

    SuggestionProvider<CommandSourceStack> suggestModes() {
        return AetherBrigadier.suggestStrings(() -> MODE_SUGGESTIONS);
    }

    SuggestionProvider<CommandSourceStack> suggestToggles() {
        return AetherBrigadier.suggestStrings(() -> TOGGLE_SUGGESTIONS);
    }

    SuggestionProvider<CommandSourceStack> suggestSlots() {
        return AetherBrigadier.suggestStrings(() -> SLOT_SUGGESTIONS);
    }

    SuggestionProvider<CommandSourceStack> suggestViews() {
        return AetherBrigadier.suggestStrings(() -> menus.registeredViewIds());
    }

    SuggestionProvider<CommandSourceStack> suggestActions() {
        return AetherBrigadier.suggestStrings(ctx -> {
            if (ctx.getSource().getSender() instanceof Player p) {
                EntityType previewType = manager.previewController().previewEntityType(p.getUniqueId());
                if (previewType != null) {
                    return combinedActions(previewType);
                }
                var active = manager.activePet(p.getUniqueId()).orElse(null);
                if (active != null) {
                    return combinedActions(active.definition().appearance().entityType());
                }
            }
            return manager.actionCoordinator().actionIds();
        });
    }

    SuggestionProvider<CommandSourceStack> suggestEntities() {
        return AetherBrigadier.suggestStrings(() -> SPAWNABLE_ENTITIES);
    }

    private static List<String> buildSpawnableEntities() {
        EntityType[] all = EntityType.values();
        List<String> out = new ArrayList<>(all.length);
        for (EntityType type : all) {
            if (type.isSpawnable()) {
                out.add(type.name().toLowerCase(Locale.ROOT));
            }
        }
        return List.copyOf(out);
    }

    @Nullable EquipmentSlot parseSlot(String raw) {
        return PetEquipmentController.parseSlot(raw);
    }

    private List<String> allPetIds() {
        List<String> out = new ArrayList<>(manager.definitions().size());
        for (PetDefinition def : manager.definitions()) {
            out.add(def.id());
        }
        return out;
    }

    private List<String> combinedActions(EntityType type) {
        var list = manager.actionCoordinator().actionsForEntity(type);
        List<String> out = new ArrayList<>(list.speciesActions().size() + list.generalActions().size() + 1);
        out.addAll(list.speciesActions());
        out.addAll(list.generalActions());
        out.add("all");
        return out;
    }

    int execActionTest(CommandSender sender, String entityRaw, String actionOrAll, boolean silent) {
        Player p = requirePlayer(sender, silent);
        if (p == null) {
            return 0;
        }
        var spec = PetCommandSupport.parseEntitySpec(entityRaw);
        if (spec == null || !spec.type().isSpawnable()) {
            feedback(p, silent).send("action.test-unsupported", TextTags.of("entity", entityRaw));
            return 0;
        }
        int count = manager.previewController().startPreview(p, spec.type(), spec.baby(), actionOrAll);
        if (count == 0) {
            feedback(p, silent).send("action.not-found", TextTags.of("action", actionOrAll));
            return 0;
        }
        if ("all".equalsIgnoreCase(actionOrAll) || "special".equalsIgnoreCase(actionOrAll)) {
            feedback(p, silent).send("action.test-showcase",
                    TextTags.of("entity", Component.translatable(spec.type().translationKey()), "count", Integer.toString(count)));
        } else {
            String cmd = manager.configHandle().get().core().commands().primary();
            feedback(p, silent).send("action.test-started",
                    TextTags.of("entity", Component.translatable(spec.type().translationKey()), "action", actionOrAll, "command", cmd));
        }
        return 1;
    }

    void diagnostics(CommandSender sender) {
        sender.sendMessage(manager.diagnostics());
        var feedback = manager.plugin().scheduler().replies(sender);
        manager.sampleDiagnostics().thenAccept(sample -> {
            if (sample.isEmpty()) return;
            feedback.execute(() -> sample.forEach((pet, state) ->
                    manager.messages().send(sender, "info.line", TextTags.of("key", pet.ownerUuid() + "/" + pet.definition().id(),
                            "value", state.display() + " " + state.navigation() + " viewers=" + state.observers().size()))));
        });
    }

    @Nullable ActivePet actionTarget(Player player) {
        var id = player.getUniqueId();
        var preview = manager.previewController().target(id);
        return preview != null ? preview : manager.livePet(id);
    }

    int onTarget(CommandSender sender, String name, boolean silent, BiConsumer<Player, Feedback> operation) {
        var target = findOnlineTarget(sender, name, silent);
        if (target == null) return 0;
        var feedback = feedback(sender, silent);
        Runnable failed = () -> feedback.send("common.operation-failed");
        manager.plugin().scheduler().runOnEntity(target, () -> {
            if (manager.closed() || !target.isOnline() || manager.userStore().getOnline(target.getUniqueId()) == null) {
                failed.run();
                return;
            }
            try {
                operation.accept(target, feedback);
            } catch (RuntimeException failure) {
                manager.plugin().getSLF4JLogger().error("Pet command failed for {}", name, failure);
                failed.run();
            }
        }, failed);
        return 1;
    }
}
