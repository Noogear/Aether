package com.aether.pets.app.pet;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.scene.ActorAppearance;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneMoveLod;
import com.aether.engine.scene.SceneOptions;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.spatial.BoundedAStar3D;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.PlaceholderService;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.action.ActionCoordinator;
import com.aether.pets.app.action.ActionHost;
import com.aether.pets.app.appearance.PetAppearanceCompiler;
import com.aether.pets.app.appearance.PetTemplateLoader.AppearanceKind;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.config.PetsVisualConfig;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Package-private factory assembling virtual pet {@link SceneHandle} groups, clickable hitbox
 * routes, nametags, deferred skin resolution, and stateless scene update helpers.
 */
final class PetSceneFactory {

    record OwnerInfo(UUID uuid, String name, int entityId, double eyeHeight) {}

    record SpawnContext(
            OwnerInfo owner, CompiledPetTemplate template, PetsConfig config,
            SceneHandle scene, int hitboxNodeIndex, PetNametagController nametag
    ) {}

    record RuntimeDeps(
            PlayerSpatialService spatial, AetherScheduler scheduler, PlaceholderService placeholders,
            ShardedEventLoopGroup loops,
            ActionCoordinator actionCoordinator, @Nullable EntityStatePatch basePatch, BoundedAStar3D search
    ) {}

    record InitialVisuals(
            @Nullable EntityStatePatch sittingPatch,
            PetEquipmentController.ResolvedEquipment equipment,
            @Nullable ResolvedSkin skin,
            @Nullable Consumer<VirtualInteraction> primaryClickHandler
    ) {}

    private PetSceneFactory() {}

    static SceneHandle spawnScene(
            SceneEngine scenes, Player player, List<SceneSpec> nodes, PetsConfig cfg
    ) {
        var loc = player.getLocation();
        var perf = cfg.runtime().performance();
        var crowd = perf.crowd();
        SceneMoveLod moveLod = crowd.farMoveIntervalTicks() > 1
                ? new SceneMoveLod(crowd.farMoveRadius(), crowd.farMoveIntervalTicks(), true)
                : SceneMoveLod.NONE;
        SceneOptions options = SceneOptions.DEFAULT
                .withOwner(player.getUniqueId())
                .withViewRadius(perf.viewDistance())
                .withVisibilityFilter(SceneEngine.INITIALLY_HIDDEN)
                .withBudgetGroup(PetManagerImpl.PET_BUDGET_GROUP)
                .withMoveLod(moveLod);
        return scenes.spawn(
                player.getWorld(), loc.getX(), loc.getY() + player.getEyeHeight(), loc.getZ(),
                loc.getYaw(), 0.0F, nodes, options
        );
    }

    static List<SceneSpec> buildSceneNodes(
            CompiledPetTemplate tpl,
            @Nullable EntityStatePatch basePatch,
            @Nullable EntityStatePatch sittingPatch,
            @Nullable ResolvedSkin skin,
            PetEquipmentController.ResolvedEquipment equip,
            PetNametagController nametag,
            Player player,
            float primaryEyeHeight,
            PetsConfig cfg,
            PetMode initialMode,
            PlaceholderService placeholders,
            @Nullable Consumer<VirtualInteraction> clickHandler
    ) {
        boolean marker = cfg.visual().interaction().hitbox().mode() == PetsVisualConfig.HitboxMode.INTERACTION_ENTITY;
        var beh = tpl.definition().behavior();
        Consumer<VirtualInteraction> primaryHandler = (cfg.visual().interaction().hitbox().mode() == PetsVisualConfig.HitboxMode.NATIVE && beh.interactable()) ? clickHandler : null;
        SceneSpec primary = buildPrimarySpec(
                tpl, cfg, basePatch, sittingPatch, null, initialMode == PetMode.HEAD_MOUNT,
                skin, equip, null, primaryHandler
        );
        SceneSpec.TextNode tag = nametag.buildNode(
                tpl.definition(), tpl.definition().visual().scale(), primaryEyeHeight, marker,
                player.getName(), player, placeholders
        );
        return (beh.interactable() && marker)
                ? List.of(primary, tag, new SceneSpec.HitboxNode(SceneSpec.ZERO_VEC, beh.hitboxWidth(), beh.hitboxHeight(), true, clickHandler))
                : List.of(primary, tag);
    }

    static void resolveDeferredSkinAsync(
            SkinService skins, ActivePetImpl pet, CompiledPetTemplate tpl, Player player
    ) {
        if (tpl.kind() != AppearanceKind.PLAYER || tpl.skinSource() == null) {
            return;
        }
        SkinSource src = tpl.skinSource();
        if (src instanceof SkinSource.Named || src instanceof SkinSource.Url || src instanceof SkinSource.PlayerId) {
            skins.resolveAsync(src, player).thenAccept(opt -> opt.ifPresent(pet::requestSkin));
        }
    }

    static PetNametagController createNametag(
            PetsConfig cfg, @Nullable String nickname, boolean visible, Player player, PlaceholderService placeholders
    ) {
        PetNametagController nametag = new PetNametagController(
                cfg.visual().nametag(), cfg.core().hooks().parseExternalPlaceholders(), cfg.core().nickname().allowMiniMessage() && player.hasPermission("aetherpets.rename.color")
        );
        nametag.updateState(nickname, visible);
        nametag.sampleOnOwnerThread(player, placeholders);
        return nametag;
    }

    static @Nullable ResolvedSkin resolveInitialSkin(SkinService skins, CompiledPetTemplate tpl, Player player) {
        return tpl.kind() == AppearanceKind.PLAYER && tpl.skinSource() != null
                ? skins.resolveSync(tpl.skinSource(), player).orElse(null)
                : null;
    }

    static SceneSpec buildLivePrimarySpec(
            SpawnContext ctx,
            RuntimeDeps deps,
            InitialVisuals init,
            boolean headMounted,
            @Nullable ResolvedSkin skin,
            PetEquipmentController.ResolvedEquipment equip,
            ActionHost.@Nullable ActionVisualState av
    ) {
        return buildPrimarySpec(
                ctx.template(), ctx.config(), deps.basePatch(), init.sittingPatch(), deps.actionCoordinator(),
                headMounted, skin, equip, av, init.primaryClickHandler()
        );
    }

    private static SceneSpec buildPrimarySpec(
            CompiledPetTemplate tpl,
            PetsConfig cfg,
            @Nullable EntityStatePatch basePatch,
            @Nullable EntityStatePatch sittingPatch,
            @Nullable ActionCoordinator coordinator,
            boolean headMounted,
            @Nullable ResolvedSkin skin,
            PetEquipmentController.ResolvedEquipment equip,
            ActionHost.@Nullable ActionVisualState av,
            @Nullable Consumer<VirtualInteraction> clickHandler
    ) {
        double scaleMult = headMounted ? cfg.runtime().headMount().scaleMultiplier() : 1.0D;
        var po = resolvePoseOverride(headMounted, av);
        var dOv = resolveDisplayOverride(av);
        EntityStatePatch overlay = resolveOverlay(tpl, coordinator, sittingPatch, headMounted, av);
        Map<EquipmentSlot, ItemStack> mergedEquip = mergeEquipment(equip.slots(), av);
        return PetAppearanceCompiler.buildPrimaryNode(tpl,
                new PetAppearanceCompiler.AppearanceRenderInput(
                        basePatch, overlay, skin, mergedEquip, equip.displayItemOverride(), scaleMult, po, dOv),
                cfg.visual(), clickHandler);
    }

    private static PetAppearanceCompiler.PoseOverride resolvePoseOverride(
            boolean headMounted, ActionHost.@Nullable ActionVisualState av
    ) {
        Pose pose = av != null && av.pose != null ? av.pose : (headMounted ? Pose.SITTING : null);
        byte extraFlags = av != null && av.elytraFlying ? ActorAppearance.ENTITY_FLAG_FALL_FLYING : (byte) 0;
        return new PetAppearanceCompiler.PoseOverride(pose, extraFlags, av != null ? av.rigOverride : null);
    }

    private static PetAppearanceCompiler.DisplayOverride resolveDisplayOverride(
            ActionHost.@Nullable ActionVisualState av
    ) {
        if (av != null && av.hasDisplayOverride) {
            return new PetAppearanceCompiler.DisplayOverride(
                    new Vector3f(av.displayScale), new Quaternionf(av.displayRotation), av.displayInterpTicks
            );
        }
        return PetAppearanceCompiler.DisplayOverride.NONE;
    }

    static void applyHeadMount(SpawnContext ctx, boolean mounted) {
        if (mounted) {
            ctx.scene().mountOnExternalEntity(ctx.owner().entityId(), 0);
        } else if (ctx.scene().externalVehicleEntityId() >= 0) {
            ctx.scene().unmountFromExternalEntity();
        }
        if (ctx.hitboxNodeIndex() >= 0) {
            if (!mounted) {
                ctx.scene().moveNode(ctx.hitboxNodeIndex(), ctx.scene().x(), ctx.scene().y(), ctx.scene().z());
            }
            ctx.scene().setNodeVisible(ctx.hitboxNodeIndex(), !mounted);
        }
    }

    static void refreshDynamicNametagAsync(
            SpawnContext ctx, RuntimeDeps deps,
            AtomicBoolean inFlight, AtomicBoolean active
    ) {
        if (!ctx.nametag().isVisible()
                || !inFlight.compareAndSet(false, true)) {
            return;
        }
        Player owner = Bukkit.getPlayer(ctx.owner().uuid());
        if (owner == null || !owner.isOnline()) {
            inFlight.set(false);
            return;
        }
        deps.scheduler().runOnEntity(owner, () -> {
            try {
                if (active.get() && ctx.nametag().sampleOnOwnerThread(owner, deps.placeholders())) {
                    ctx.nametag().publish(ctx, deps, active);
                }
            } finally {
                inFlight.set(false);
            }
        }, () -> inFlight.set(false));
    }

    private static @Nullable EntityStatePatch resolveOverlay(
            CompiledPetTemplate tpl, @Nullable ActionCoordinator coordinator, @Nullable EntityStatePatch sittingPatch,
            boolean headMounted, ActionHost.@Nullable ActionVisualState av
    ) {
        if (av != null && coordinator != null) {
            EntityStatePatch tp = coordinator.overlay(tpl.definition().appearance().entityType(), av);
            if (tp == null && av.pose == Pose.SITTING) return sittingPatch;
            if (tp != null) {
                return tp;
            }
        }
        return headMounted ? sittingPatch : null;
    }

    private static Map<EquipmentSlot, ItemStack> mergeEquipment(
            Map<EquipmentSlot, ItemStack> base, ActionHost.@Nullable ActionVisualState av
    ) {
        if (av == null || av.tempEquipment.isEmpty()) {
            return base;
        }
        EnumMap<EquipmentSlot, ItemStack> merged = new EnumMap<>(EquipmentSlot.class);
        merged.putAll(base);
        merged.putAll(av.tempEquipment);
        return merged;
    }

    static String pickRandomPetId(List<com.aether.pets.api.PetDefinition> unlocked, String currentId) {
        if (unlocked.size() == 1) {
            return unlocked.getFirst().id();
        }
        var rng = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = 0; i < 4; i++) {
            String candidate = unlocked.get(rng.nextInt(unlocked.size())).id();
            if (!candidate.equalsIgnoreCase(currentId)) {
                return candidate;
            }
        }
        return unlocked.get(0).id().equalsIgnoreCase(currentId) ? unlocked.get(1).id() : unlocked.get(0).id();
    }

    static ActivePetImpl spawnActive(
            Player player,
            CompiledPetTemplate tpl,
            PetUserData data,
            PetPack pack,
            PetManagerImpl.EngineServices engine,
            com.aether.engine.runtime.AetherScheduler scheduler,
            @Nullable Function<UUID, VirtualInteraction.EntityRoute> sink
    ) {
        var cfg = pack.config().get();
        PetMode mode = pack.mode(data);
        var basePatch = pack.patches().baseFor(tpl.definition().id().toLowerCase(java.util.Locale.ROOT));
        var sitPatch = pack.patches().sittingFor(tpl.definition().id().toLowerCase(java.util.Locale.ROOT));
        var resolvedEquip = pack.equipment().resolve(tpl, data, player, engine.items());
        ResolvedSkin initialSkin = resolveInitialSkin(engine.skins(), tpl, player);
        float eyeHeight = PetAppearanceCompiler.eyeHeightOf(tpl, basePatch);
        PetNametagController nametag = createNametag(cfg, data.nickname(), data.nicknameVisible(), player, engine.placeholders());
        var hitbox = cfg.visual().interaction().hitbox().mode();
        var click = sink != null && hitbox != PetsVisualConfig.HitboxMode.NONE && tpl.definition().behavior().interactable()
                ? sink.apply(player.getUniqueId()) : null;
        List<SceneSpec> nodes = buildSceneNodes(
                tpl, basePatch, sitPatch, initialSkin, resolvedEquip, nametag, player, eyeHeight, cfg, mode, engine.placeholders(), click);
        var ownerInfo = new OwnerInfo(player.getUniqueId(), player.getName(), player.getEntityId(),
                player.getEyeHeight());
        var deps = new RuntimeDeps(engine.spatial(), scheduler, engine.placeholders(),
                engine.loops(), pack.actions(), basePatch, searchFor(engine, ownerInfo.uuid()));
        var visuals = new InitialVisuals(sitPatch, resolvedEquip, initialSkin,
                hitbox == PetsVisualConfig.HitboxMode.NATIVE ? click : null);
        SceneHandle handle = spawnScene(engine.scenes(), player, nodes, cfg);
        var context = new SpawnContext(ownerInfo, tpl, cfg, handle, nodes.size() > 2 ? 2 : -1, nametag);
        ActivePetImpl pet = initializeScene(context, deps, visuals, nodes.getFirst(), data.nicknameVisible(), mode);
        pet.seedOwnerFlags(player.isGliding(), player.isSwimming(), player.isSleeping(), player.isInsideVehicle());
        return pet;
    }

    private static ActivePetImpl initializeScene(SpawnContext context, RuntimeDeps deps,
            InitialVisuals visuals, SceneSpec initialPrimary, boolean nicknameVisible, PetMode mode) {
        var handle = context.scene();
        var tpl = context.template();
        try {
            handle.mountNodes(0, 1);
            handle.setNodeVisible(1, nicknameVisible);
            if ((tpl.kind() == AppearanceKind.ITEM_DISPLAY || tpl.kind() == AppearanceKind.BLOCK_DISPLAY)
                    && !tpl.render().displayOptions().visible()) {
                handle.setNodeVisible(0, false);
            }
            if (mode == PetMode.HEAD_MOUNT) {
                applyHeadMount(context, true);
            }
            return new ActivePetImpl(context, deps, visuals, initialPrimary, mode);
        } catch (RuntimeException | Error failure) {
            handle.close();
            throw failure;
        }
    }

    private static BoundedAStar3D searchFor(PetManagerImpl.EngineServices engine, UUID ownerId) {
        return engine.searches().get(engine.loops().shardFor(ownerId).index());
    }
}
