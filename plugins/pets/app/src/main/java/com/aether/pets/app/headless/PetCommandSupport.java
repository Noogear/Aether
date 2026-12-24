package com.aether.pets.app.headless;

import com.aether.engine.text.MessageCatalog;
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

/**
 * Shared Brigadier argument helpers, silent-flag message routing, mode/toggle parsing,
 * nickname validation, and contextual tab-completion providers for {@code AetherPets}.
 */
public final class PetCommandSupport {

    public static final String PERM_ADMIN = "aetherpets.admin";
    public static final String PERM_RENAME = "aetherpets.rename";
    public static final String PERM_NAMETAG = "aetherpets.nametag";
    public static final String PERM_RANDOM = "aetherpets.random";
    public static final String PERM_MODE = "aetherpets.mode";

    private static final String RENAME_COOLDOWN_KEY = "aetherpets:rename";
    private static final List<String> MODE_SUGGESTIONS = List.of("hover", "shoulder", "head", "perch_left", "perch_right", "cycle");
    private static final List<String> TOGGLE_SUGGESTIONS = List.of("on", "off", "toggle");
    private static final List<String> SLOT_SUGGESTIONS = List.of(
            "main-hand", "off-hand", "helmet", "chestplate", "leggings", "boots", "body", "saddle"
    );
    private static final List<String> SPAWNABLE_ENTITIES = buildSpawnableEntities();

    private final PetManagerImpl manager;
    private final PetMenuCoordinator menus;
    private final PetEquipmentActions equipActions;

    public PetCommandSupport(
            PetManagerImpl manager,
            PetMenuCoordinator menus, PetEquipmentActions equipActions
    ) {
        this.manager = manager;
        this.menus = menus;
        this.equipActions = equipActions;
    }

    PetManagerImpl manager() { return manager; }
    MessageCatalog messages() { return manager.messages(); }
    PetMenuCoordinator menus() { return menus; }
    PetEquipmentActions equipActions() { return equipActions; }

    void send(CommandSender sender, boolean silent, String key, TagResolver... tags) {
        if (!silent) {
            feedback(manager, sender, () -> manager.messages().send(sender, key, tags));
        }
    }

    void result(CommandSender sender, boolean silent, boolean ok, String key, TagResolver... tags) {
        if (ok) send(sender, silent, key, tags);
        else send(sender, silent, "common.operation-failed");
    }

    @Nullable Player requirePlayer(CommandSender sender, boolean silent) {
        if (sender instanceof Player player) {
            return player;
        }
        send(sender, silent, "common.player-only");
        return null;
    }

    @Nullable Player findOnlineTarget(CommandSender sender, String name, boolean silent) {
        Player target = Bukkit.getPlayerExact(name);
        if (target == null) {
            send(sender, silent, "common.invalid-player", TextTags.of("player", name));
        }
        return target;
    }

    boolean applyRename(CommandSender feedback, Player target, String rawName, boolean adminBypass, boolean silent) {
        if ("clear".equalsIgnoreCase(rawName.trim())) {
            manager.setNickname(target, null);
            send(feedback, silent, "pet.rename-cleared");
            return true;
        }
        var nickCfg = manager.configHandle().get().core().nickname();
        if (!adminBypass && rawName.indexOf('<') >= 0
                && (!nickCfg.allowMiniMessage() || !target.hasPermission("aetherpets.rename.color"))) {
            send(feedback, silent, "common.no-permission");
            return false;
        }
        if (!adminBypass && nickCfg.cooldownSeconds() > 0) {
            long remMs = manager.cooldowns().remainingMillis(target.getUniqueId(), RENAME_COOLDOWN_KEY);
            if (remMs > 0L) {
                send(feedback, silent, "pet.rename-cooldown", TextTags.of("seconds", Long.toString((remMs + 999L) / 1_000L)));
                return false;
            }
        }
        if (!adminBypass) {
            var res = PetNametagController.validateNickname(rawName, nickCfg);
            if (res instanceof PetNametagController.NicknameValidation.Invalid inv) {
                sendRenameError(feedback, silent, inv.reason(), nickCfg.minLength(), nickCfg.maxLength());
                return false;
            }
            if (nickCfg.cooldownSeconds() > 0) {
                manager.cooldowns().tryAcquire(target.getUniqueId(), RENAME_COOLDOWN_KEY, Duration.ofSeconds(nickCfg.cooldownSeconds()));
            }
        }
        manager.setNickname(target, rawName.trim());
        send(feedback, silent, "pet.renamed", TextTags.of("nickname", rawName.trim()));
        return true;
    }

    private void sendRenameError(
            CommandSender sender, boolean silent, String reason, int min, int max
    ) {
        if ("VISIBLE_TOO_SHORT".equals(reason)) {
            send(sender, silent, "pet.rename-too-short", TextTags.of("min", Integer.toString(min)));
        } else if ("VISIBLE_TOO_LONG".equals(reason) || "RAW_TOO_LONG".equals(reason)) {
            send(sender, silent, "pet.rename-too-long", TextTags.of("max", Integer.toString(max)));
        } else if ("BLOCKED_WORD".equals(reason)) {
            send(sender, silent, "pet.rename-blocked-word");
        } else {
            send(sender, silent, "pet.rename-invalid-chars");
        }
    }

    @Nullable PetMode resolveModeInput(String raw, PetMode current) {
        if ("cycle".equalsIgnoreCase(raw)) {
            return current.cycle();
        }
        return PetMode.parse(raw);
    }

    String localizedMode(PetMode mode) {
        return manager.messages().plain("mode." + mode.id());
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

    boolean currentEnabled(Player target) {
        return manager.userData(target.getUniqueId()).map(PetUserData::enabled).orElse(true);
    }

    boolean currentNametag(Player target) {
        return manager.userData(target.getUniqueId()).map(PetUserData::nicknameVisible).orElse(false);
    }

    boolean currentRandom(Player target) {
        return manager.userData(target.getUniqueId()).map(PetUserData::randomOnRespawn).orElse(false);
    }

    boolean currentHideOthers(Player target) {
        return manager.userData(target.getUniqueId()).map(PetUserData::hideOthers).orElse(false);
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
            send(p, silent, "action.test-unsupported", TextTags.of("entity", entityRaw));
            return 0;
        }
        int count = manager().previewController().startPreview(p, spec.type(), spec.baby(), actionOrAll);
        if (count == 0) {
            send(p, silent, "action.not-found", TextTags.of("action", actionOrAll));
            return 0;
        }
        if ("all".equalsIgnoreCase(actionOrAll) || "special".equalsIgnoreCase(actionOrAll)) {
            send(p, silent, "action.test-showcase",
                    TextTags.of("entity", spec.type().name(), "count", Integer.toString(count)));
        } else {
            String cmd = manager().configHandle().get().core().commands().primary();
            send(p, silent, "action.test-started",
                    TextTags.of("entity", spec.type().name(), "action", actionOrAll, "command", cmd));
        }
        return 1;
    }

    void diagnostics(CommandSender sender) {
        sender.sendMessage(manager.diagnostics());
        manager.sampleDiagnostics().thenAccept(sample -> {
            if (sample.isEmpty()) return;
            feedback(manager, sender, () -> sample.forEach((pet, state) ->
                    messages().send(sender, "info.line", TextTags.of("key", pet.ownerUuid() + "/" + pet.definition().id(),
                            "value", state.display() + " " + state.navigation() + " viewers=" + state.observers().size()))));
        });
    }

    static void feedback(PetManagerImpl manager, CommandSender sender, Runnable task) {
        var scheduler = manager.plugin().scheduler();
        if (sender instanceof org.bukkit.entity.Entity entity) scheduler.runOnEntity(entity, task, null);
        else if (sender instanceof org.bukkit.command.BlockCommandSender command) {
            var block = command.getBlock();
            scheduler.runAtBlock(block.getWorld(), block.getX(), block.getZ(), task);
        } else scheduler.runGlobal(task);
    }

    @Nullable ActivePet actionTarget(Player player) {
        var id = player.getUniqueId();
        var preview = manager.previewController().target(id);
        return preview != null ? preview : manager.livePet(id);
    }

    int onTarget(CommandSender sender, String name, boolean silent, java.util.function.Consumer<Player> operation) {
        var target = findOnlineTarget(sender, name, silent);
        if (target == null) return 0;
        Runnable failed = () -> send(sender, silent, "common.operation-failed");
        manager.plugin().scheduler().runOnEntity(target, () -> {
            if (manager.closed() || !target.isOnline() || manager.userStore().getOnline(target.getUniqueId()) == null) {
                failed.run();
                return;
            }
            try {
                operation.accept(target);
            } catch (RuntimeException failure) {
                manager.plugin().getSLF4JLogger().error("Pet command failed for {}", name, failure);
                failed.run();
            }
        }, failed);
        return 1;
    }
}
