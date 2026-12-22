package com.aether.pets.app.pet;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.scene.ActorAppearance;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.spatial.SpatialProbe;
import com.aether.engine.text.PlaceholderService;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.action.ActionCoordinator;
import com.aether.pets.app.action.ActionDslCompiler;
import com.aether.pets.app.action.ActionHost;
import com.aether.pets.app.action.ActionStateMachine;
import com.aether.pets.app.appearance.PetAppearanceCompiler;
import com.aether.pets.app.appearance.PetTemplateLoader.AppearanceKind;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.config.PetsVisualConfig;
import com.aether.pets.app.navigation.PetNavigator;
import com.aether.pets.app.navigation.ShoulderPerchTracker;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Package-private factory assembling virtual pet {@link SceneHandle} groups, clickable hitbox
 * routes, nametags, deferred skin resolution, and stateless scene update helpers.
 */
final class PetSceneFactory {

    record OwnerInfo(UUID uuid, String name, int entityId, double eyeHeight, double scale) {}

    record SpawnContext(
            OwnerInfo owner, CompiledPetTemplate template, PetsConfig config,
            SceneHandle scene, int hitboxNodeIndex, PetNametagController nametag
    ) {}

    record RuntimeDeps(
            PlayerSpatialService spatial, AetherScheduler scheduler, PlaceholderService placeholders,
            ItemRegistry items, ShardedEventLoopGroup loops,
            ActionCoordinator actionCoordinator, @Nullable EntityStatePatch basePatch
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
        return scenes.spawnGroup(
                player.getWorld(), loc.getX(), loc.getY() + player.getEyeHeight(), loc.getZ(),
                loc.getYaw(), 0.0F, nodes, cfg.runtime().performance().viewDistance(), null
        );
    }

    static List<SceneSpec> buildSceneNodes(
            CompiledPetTemplate tpl,
            @Nullable EntityStatePatch basePatch,
            @Nullable ResolvedSkin skin,
            PetEquipmentController.ResolvedEquipment equip,
            PetNametagController nametag,
            Player player,
            float primaryEyeHeight,
            PetsConfig cfg,
            PlaceholderService placeholders,
            @Nullable BiConsumer<UUID, VirtualInteraction> interactionSink
    ) {
        UUID ownerId = player.getUniqueId();
        Consumer<VirtualInteraction> clickHandler = interactionSink != null
                ? event -> interactionSink.accept(ownerId, event)
                : null;
        var input = new PetAppearanceCompiler.AppearanceRenderInput(
                basePatch, null, skin, equip.slots(), equip.displayItemOverride(), 1.0D,
                PetAppearanceCompiler.PoseOverride.NONE, PetAppearanceCompiler.DisplayOverride.NONE
        );
        boolean marker = cfg.visual().interaction().hitbox().mode() == PetsVisualConfig.HitboxMode.INTERACTION_ENTITY;
        var beh = tpl.definition().behavior();
        Consumer<VirtualInteraction> primaryHandler = (!marker && beh.interactable()) ? clickHandler : null;
        SceneSpec primary = PetAppearanceCompiler.buildPrimaryNode(tpl, input, cfg.visual(), primaryHandler);
        SceneSpec.TextNode tag = nametag.buildNode(
                tpl.definition(), tpl.definition().visual().scale(), primaryEyeHeight, marker,
                player.getName(), player, placeholders
        );
        return (beh.interactable() && marker)
                ? List.of(primary, tag, new SceneSpec.HitboxNode(SceneSpec.ZERO_VEC, beh.hitboxWidth(), beh.hitboxHeight(), true, clickHandler))
                : List.of(primary, tag);
    }

    static void resolveDeferredSkinAsync(
            SkinService skins, ShardedEventLoopGroup loops, ActivePetImpl pet, CompiledPetTemplate tpl, Player player
    ) {
        if (tpl.kind() != AppearanceKind.PLAYER || tpl.skinSource() == null) {
            return;
        }
        SkinSource src = tpl.skinSource();
        if (src instanceof SkinSource.Named || src instanceof SkinSource.Url || src instanceof SkinSource.PlayerId) {
            skins.resolveAsync(src, player).thenAccept(opt ->
                    opt.ifPresent(resolved -> loops.executeFor(pet.ownerUuid(), () -> pet.applyLiveSkin(resolved))));
        }
    }

    static PetNametagController createNametag(
            PetsConfig cfg, @Nullable String nickname, boolean visible, Player player, PlaceholderService placeholders
    ) {
        PetNametagController nametag = new PetNametagController(
                cfg.visual().nametag(), cfg.core().hooks().parseExternalPlaceholders(), cfg.core().nickname().allowMiniMessage()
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

    static PetEquipmentController.ResolvedEquipment resolveInitialEquipment(
            PetEquipmentController controller, CompiledPetTemplate tpl, PetUserData data,
            Player player, ItemRegistry items
    ) {
        return controller.resolve(tpl, data, player, items);
    }

    static SceneSpec buildLivePrimarySpec(
            SpawnContext ctx,
            RuntimeDeps deps,
            InitialVisuals init,
            PetMode targetMode,
            boolean perchedVisual,
            boolean displayMountable,
            @Nullable ResolvedSkin skin,
            PetEquipmentController.ResolvedEquipment equip,
            ActionHost.@Nullable ActionVisualState av
    ) {
        double scaleMult = targetMode == PetMode.HEAD_MOUNT ? ctx.config().runtime().perch().headScaleMultiplier() : 1.0D;
        var po = resolvePoseOverride(perchedVisual, av);
        var dOv = resolveDisplayOverride(targetMode, displayMountable, ctx.config(), ctx.owner().scale(), av);
        EntityStatePatch overlay = resolveOverlay(ctx.template(), deps.actionCoordinator(), init.sittingPatch(), perchedVisual, av);
        Map<EquipmentSlot, ItemStack> mergedEquip = mergeEquipment(equip.slots(), av);
        return PetAppearanceCompiler.buildPrimaryNode(ctx.template(),
                new PetAppearanceCompiler.AppearanceRenderInput(
                        deps.basePatch(), overlay, skin, mergedEquip, equip.displayItemOverride(), scaleMult, po, dOv),
                ctx.config().visual(), init.primaryClickHandler());
    }

    private static PetAppearanceCompiler.PoseOverride resolvePoseOverride(
            boolean perchedVisual, ActionHost.@Nullable ActionVisualState av
    ) {
        Pose pose = av != null && av.pose != null ? av.pose : (perchedVisual ? Pose.SITTING : null);
        byte extraFlags = av != null && av.elytraFlying ? ActorAppearance.ENTITY_FLAG_FALL_FLYING : (byte) 0;
        return new PetAppearanceCompiler.PoseOverride(pose, extraFlags, av != null ? av.rigOverride : null);
    }

    private static PetAppearanceCompiler.DisplayOverride resolveDisplayOverride(
            PetMode targetMode, boolean displayMountable, PetsConfig cfg, double ownerScale,
            ActionHost.@Nullable ActionVisualState av
    ) {
        Vector3fc trans = (displayMountable && (targetMode == PetMode.PERCH_LEFT || targetMode == PetMode.PERCH_RIGHT))
                ? ShoulderPerchTracker.displayShoulderTranslation(targetMode, cfg.runtime().perch().offsets(), ownerScale)
                : null;
        if (av != null && av.hasDisplayOverride) {
            return new PetAppearanceCompiler.DisplayOverride(
                    trans, new Vector3f(av.displayScale), new Quaternionf(av.displayRotation), av.displayInterpTicks
            );
        }
        return PetAppearanceCompiler.DisplayOverride.translationOnly(trans);
    }

    static boolean applyExternalMount(SpawnContext ctx, PetMode targetMode, boolean displayMountable) {
        boolean extMount = targetMode == PetMode.HEAD_MOUNT
                || (displayMountable && (targetMode == PetMode.PERCH_LEFT || targetMode == PetMode.PERCH_RIGHT));
        if (extMount) {
            ctx.scene().mountOnExternalEntity(ctx.owner().entityId(), 0);
        } else if (ctx.scene().externalVehicleEntityId() >= 0) {
            ctx.scene().unmountFromExternalEntity();
        }
        boolean perched = targetMode.isPerched();
        if (ctx.hitboxNodeIndex() >= 0) {
            ctx.scene().setNodeVisible(ctx.hitboxNodeIndex(), !perched);
        }
        return perched;
    }

    static void pushNametag(
            SpawnContext ctx, PlaceholderService placeholders, double primaryEyeHeight,
            @Nullable String nickname, boolean visible, @Nullable Player owner
    ) {
        ctx.nametag().updateState(nickname, visible);
        if (owner != null) {
            ctx.nametag().sampleOnOwnerThread(owner, placeholders);
        }
        ctx.scene().setNodeVisible(1, visible);
        if (visible) {
            boolean marker = ctx.config().visual().interaction().hitbox().mode() == PetsVisualConfig.HitboxMode.INTERACTION_ENTITY;
            ctx.scene().updateNode(1, ctx.nametag().buildNode(ctx.template().definition(),
                    ctx.template().definition().visual().scale(), (float) primaryEyeHeight,
                    marker, ctx.owner().name(), owner, placeholders));
        }
    }

    static void refreshDynamicNametagAsync(
            SpawnContext ctx, RuntimeDeps deps, double primaryEyeHeight,
            AtomicBoolean inFlight, AtomicBoolean active
    ) {
        if (!ctx.nametag().isVisible() || !ctx.nametag().requiresPlaceholderSampling()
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
                    pushNametag(ctx, deps.placeholders(), primaryEyeHeight, ctx.nametag().nickname(), ctx.nametag().isVisible(), owner);
                }
            } finally {
                inFlight.set(false);
            }
        }, () -> inFlight.set(false));
    }

    static void refreshVoxelMaskAsync(
            SceneHandle scene, PetNavigator navigator, AetherScheduler scheduler, AtomicBoolean probeInFlight
    ) {
        double px = navigator.physicsX(), py = navigator.physicsY(), pz = navigator.physicsZ();
        if (scene.externalVehicleEntityId() >= 0 || !navigator.voxels().needsRefresh(px, py, pz)
                || !probeInFlight.compareAndSet(false, true)) {
            return;
        }
        int cx = (int) Math.floor(px), cy = (int) Math.floor(py), cz = (int) Math.floor(pz);
        World world = scene.world();
        SpatialProbe.samplePassabilityMask27Async(scheduler, world, cx, cy, cz, mask -> {
            navigator.voxels().update(cx, cy, cz, mask);
            probeInFlight.set(false);
        });
    }

    private static @Nullable EntityStatePatch resolveOverlay(
            CompiledPetTemplate tpl, ActionCoordinator coordinator, @Nullable EntityStatePatch sittingPatch,
            boolean perchedVisual, ActionHost.@Nullable ActionVisualState av
    ) {
        if (av != null && av.trait != null) {
            EntityStatePatch tp = coordinator.traitPatch(tpl.definition().appearance().entityType(), av.trait);
            if (tp != null) {
                return tp;
            }
        }
        return perchedVisual ? sittingPatch : null;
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
            PetsConfig cfg,
            PetManagerImpl.EngineServices engine,
            PetEquipmentController equipment,
            PetAppearanceCompiler.CompiledPatchSet patches,
            ActionCoordinator actionCoordinator,
            com.aether.engine.runtime.AetherScheduler scheduler,
            @Nullable BiConsumer<UUID, VirtualInteraction> sink
    ) {
        UUID uid = player.getUniqueId();
        PetMode mode = tpl.definition().movement().mode() != null ? tpl.definition().movement().mode() : data.mode();
        var basePatch = patches.baseFor(tpl.definition().id().toLowerCase(java.util.Locale.ROOT));
        var sitPatch = patches.sittingFor(tpl.definition().appearance().entityType());
        var resolvedEquip = resolveInitialEquipment(equipment, tpl, data, player, engine.items());
        ResolvedSkin initialSkin = resolveInitialSkin(engine.skins(), tpl, player);
        float eyeHeight = PetAppearanceCompiler.eyeHeightOf(tpl, basePatch);
        PetNametagController nametag = createNametag(cfg, data.nickname(), data.nicknameVisible(), player, engine.placeholders());
        List<SceneSpec> nodes = buildSceneNodes(
                tpl, basePatch, initialSkin, resolvedEquip, nametag, player, eyeHeight, cfg, engine.placeholders(), sink);
        SceneHandle handle = spawnScene(engine.scenes(), player, nodes, cfg);
        handle.mountNodes(0, 1);
        handle.setNodeVisible(1, data.nicknameVisible());
        var ownerInfo = new OwnerInfo(uid, player.getName(), player.getEntityId(),
                player.getEyeHeight(), readOwnerScale(player));
        boolean marker = cfg.visual().interaction().hitbox().mode() == PetsVisualConfig.HitboxMode.INTERACTION_ENTITY;
        Consumer<VirtualInteraction> primaryClick = (!marker && tpl.definition().behavior().interactable() && sink != null)
                ? ev -> sink.accept(uid, ev) : null;
        return new ActivePetImpl(
                new SpawnContext(ownerInfo, tpl, cfg, handle, nodes.size() > 2 ? 2 : -1, nametag),
                new RuntimeDeps(engine.spatial(), scheduler, engine.placeholders(),
                        engine.items(), engine.loops(), actionCoordinator, basePatch),
                new InitialVisuals(sitPatch, resolvedEquip, initialSkin, primaryClick),
                mode, eyeHeight
        );
    }

    static PetAction.Result dispatchPlayAction(
            ActivePetImpl pet, ActionStateMachine machine, SpawnContext ctx,
            RuntimeDeps deps, AtomicBoolean active, String actionId
    ) {
        Objects.requireNonNull(actionId, "actionId");
        EntityType type = ctx.template().definition().appearance().entityType();
        ActionDslCompiler.CompiledAction compiled = deps.actionCoordinator().findCompiled(actionId, type);
        if (compiled != null) {
            if (pet.currentActionId() != null && compiled.priority() < pet.currentActionPriority()) {
                return PetAction.Result.BLOCKED;
            }
            deps.loops().executeFor(ctx.owner().uuid(), () -> {
                if (active.get()) machine.startCompiled(compiled);
            });
            return PetAction.Result.STARTED;
        }
        PetAction spi = deps.actionCoordinator().findSpi(actionId);
        if (spi != null) {
            if (!spi.supports(type)) return PetAction.Result.UNSUPPORTED;
            if (pet.currentActionId() != null && spi.category().priority() < pet.currentActionPriority()) {
                return PetAction.Result.BLOCKED;
            }
            deps.loops().executeFor(ctx.owner().uuid(), () -> {
                if (active.get()) machine.startSpi(spi);
            });
            return PetAction.Result.STARTED;
        }
        return deps.actionCoordinator().exists(actionId) ? PetAction.Result.UNSUPPORTED : PetAction.Result.NOT_FOUND;
    }

    static double readOwnerScale(Player player) {
        var attr = player.getAttribute(org.bukkit.attribute.Attribute.SCALE);
        return attr != null ? attr.getValue() : 1.0D;
    }
}
