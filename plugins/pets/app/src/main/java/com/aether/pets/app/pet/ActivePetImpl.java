package com.aether.pets.app.pet;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.KeyedCoalescer.Refresh;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.spatial.PlayerPose;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetEvents;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.action.ActionCoordinator;
import com.aether.pets.app.action.ActionHost;
import com.aether.pets.app.action.ActionStateMachine;
import com.aether.pets.app.action.ActionTriggers.ImpulseRule;
import com.aether.pets.app.action.ActionTriggers.ImpulseRules;
import com.aether.pets.app.action.ActionTriggers;
import com.aether.pets.app.action.OwnerGestureDetector;
import com.aether.pets.app.appearance.PetTemplateLoader.AppearanceKind;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.config.PetsVisualConfig;
import com.aether.pets.app.navigation.PetNavigator;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Live runtime pet instance backed by a multi-node {@link SceneHandle}, shard-driven navigation,
 * {@link ActionStateMachine} choreography, and {@link OwnerGestureDetector} reactions.
 */
public final class ActivePetImpl implements ActivePet, ActionHost, AutoCloseable {

    private final PetSceneFactory.SpawnContext ctx;
    private final PetSceneFactory.RuntimeDeps deps;
    private final PetSceneFactory.InitialVisuals initVisuals;
    private final PetNavigator navigator;
    private final PetMotion motion;
    private long tickCounter;
    private final PlayerPose poseScratch = new PlayerPose();
    private final ActionStateMachine actionMachine;
    private final ActionStateMachine.FrameOutput actionFrame = new ActionStateMachine.FrameOutput();
    private final ImpulseRules impulses;
    private final OwnerGestureDetector gestureDetector = new OwnerGestureDetector();
    private final OwnerGestureDetector.TriggerSignal triggerSignal = new OwnerGestureDetector.TriggerSignal();
    private final @Nullable Refresh nametagSample;
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final boolean isDisplay;

    private volatile PetMode mode;
    private volatile PetMode requestedMode;
    private @Nullable ResolvedSkin currentSkin;
    private volatile @Nullable ResolvedSkin desiredSkin;
    private volatile PetEquipmentController.ResolvedEquipment desiredEquipment;
    private final AtomicBoolean combatHidden = new AtomicBoolean();
    private final Refresh modelRefresh = new Refresh();
    private volatile @Nullable String currentActionId;
    private volatile int currentActionPriority;
    private PetEquipmentController.ResolvedEquipment currentEquipment;
    private volatile boolean gliding, swimming, sleeping, riding;
    private ResourceScope.@Nullable Registration lifetime;
    private ResourceScope.@Nullable Registration tickRegistration;
    private ResourceScope.@Nullable Registration nametagRegistration;
    private ActionHost.@Nullable ActionVisualState activeVisual;
    ActivePetImpl(
            PetSceneFactory.SpawnContext ctx, PetSceneFactory.RuntimeDeps deps,
            PetSceneFactory.InitialVisuals initVisuals, SceneSpec initialPrimary, PetMode initialMode
    ) {
        this.ctx = ctx;
        nametagSample = ctx.nametag().requiresPlaceholderSampling() ? new Refresh() : null;
        this.deps = deps;
        impulses = deps.actionCoordinator().triggers().reactions().activeImpulses();
        this.initVisuals = initVisuals;
        mode = requestedMode = initialMode;
        currentSkin = desiredSkin = initVisuals.skin();
        currentEquipment = desiredEquipment = initVisuals.equipment();
        AppearanceKind kind = ctx.template().kind();
        this.isDisplay = kind == AppearanceKind.ITEM_DISPLAY || kind == AppearanceKind.BLOCK_DISPLAY;
        var def = ctx.template().definition();
        var effectiveMove = ctx.config().runtime().movement().withOverrides(def.visual(), def.movement());
        this.navigator = new PetNavigator(ctx.scene().x(), ctx.scene().y(), ctx.scene().z(),
                effectiveMove, initialMode == PetMode.SHOULDER_FOLLOW, deps.search());
        int interval = ctx.config().runtime().performance().lodIdleIntervalTicks();
        if (isDisplay) interval = Math.clamp(initialPrimary.displayTransformOf().posRotInterpolationTicks(), 1, interval);
        this.motion = new PetMotion(ctx, deps, navigator, initialMode, interval);
        this.navigator.snapTo(ctx.scene().x(), ctx.scene().y(), ctx.scene().z(), ctx.scene().yaw(), 0.0F);
        this.actionMachine = new ActionStateMachine(this);
        if (isDisplay) {
            this.actionMachine.prepareDisplay(initialPrimary);
        }
    }

    boolean bindTick(java.util.function.Predicate<Player> filter, PetVisibilityPolicy policy, PetSessionState state) {
        var loop = deps.loops().shardFor(ownerUuid());
        Runnable detach = () -> {
            state.activePet.compareAndSet(this, null);
            close();
        };
        return loop.tryStart(() -> {
            if (!active.get()) return;
            lifetime = loop.onStop(detach);
            if (policy.isCombatHidden(ownerUuid())) combatHidden.set(true);
            tickRegistration = loop.registerTick(1, () -> {
                if (isActive()) onShardTick(policy);
                else detach.run();
            });
            if (nametagSample != null) {
                nametagRegistration = loop.registerTick(20, () -> {
                    if (isActive() && ctx.nametag().isVisible() && readOwnerPose()) refreshNametag();
                });
            }
            ctx.scene().setVisibilityFilter(filter);
        }, detach);
    }

    void seedOwnerFlags(boolean isGliding, boolean isSwimming, boolean isSleeping, boolean isRiding) {
        this.gliding = isGliding;
        this.swimming = isSwimming;
        this.sleeping = isSleeping;
        this.riding = isRiding;
    }

    void updateOwnerMotionFlags(boolean isGliding) {
        this.gliding = isGliding;
    }

    void updateOwnerStateFlags(boolean isSwimming, boolean isSleeping, boolean isRiding) {
        this.swimming = isSwimming;
        this.sleeping = isSleeping;
        this.riding = isRiding;
    }

    void triggerHurtImpulse(double damage) {
        var rule = impulses.hurt();
        if (rule.acceptsDamage(damage)) enqueueImpulse(0, rule);
    }

    void triggerAttackImpulse(boolean swing) {
        var rule = impulses.attack();
        if (rule.acceptsAttack(swing)) enqueueImpulse(1, rule);
    }

    void triggerConsumeImpulse() {
        if (impulses.consume().enabled()) enqueueImpulse(2, impulses.consume());
    }

    private void enqueueImpulse(int index, ImpulseRule rule) {
        deps.loops().executeFor(ownerUuid(), () -> playIfPresent(gestureDetector.trigger(index, rule), rule.priority()));
    }

    void refreshVisibility() { ctx.scene().refreshVisibility(); }

    void requestMode(PetMode nextMode) {
        if (requestedMode == nextMode) return;
        requestedMode = nextMode;
        deps.loops().executeFor(ownerUuid(), () -> applyMode(nextMode));
    }

    private void applyMode(PetMode nextMode) {
        if (!active.get() || mode == nextMode) return;
        boolean wasMounted = mode == PetMode.HEAD_MOUNT;
        boolean nextMounted = nextMode == PetMode.HEAD_MOUNT;
        this.mode = nextMode;
        motion.onModeChanged(nextMode);
        if (wasMounted != nextMounted) {
            PetSceneFactory.applyHeadMount(ctx, nextMounted);
            pushPrimaryNode();
        }
        refreshVisibility();
    }

    void requestSkin(ResolvedSkin next) {
        if (next.equals(desiredSkin)) return;
        desiredSkin = next;
        refreshEquipment();
    }

    void requestEquipment(PetEquipmentController.ResolvedEquipment next) {
        if (next.equals(desiredEquipment)) return;
        desiredEquipment = next;
        refreshEquipment();
    }

    void updateNametagState(@Nullable String nickname, boolean visible, @Nullable Player owner) {
        ctx.nametag().updateState(nickname, visible);
        if (visible && owner != null) ctx.nametag().sampleOnOwnerThread(owner, deps.placeholders());
        ctx.nametag().publish(ctx, deps, active);
    }

    CompiledPetTemplate templateRef() { return ctx.template(); }

    @Override public UUID ownerUuid() { return ctx.owner().uuid(); }
    @Override public PetDefinition definition() { return ctx.template().definition(); }
    @Override public PetMode mode() { return mode; }
    @Override public boolean isActive() { return active.get() && ctx.scene().isAlive(); }
    @Override public double x() { return motion.lastSentX; }
    @Override public double y() { return motion.lastSentY; }
    @Override public double z() { return motion.lastSentZ; }
    @Override public float yaw() { return motion.lastSentBodyYaw; }
    @Override public float pitch() { return motion.lastSentPitch; }
    @Override public @Nullable String currentActionId() { return currentActionId; }

    int currentActionPriority() { return currentActionPriority; }

    public void triggerAction(String id) {
        deps.loops().executeFor(ownerUuid(), () -> playActionOnShard(id, -1));
    }

    @Override
    public CompletableFuture<PetAction.Result> playAction(String id) {
        return deps.loops().shardFor(ownerUuid()).submit(() -> playActionOnShard(id, -1), 5, TimeUnit.SECONDS);
    }

    @Override
    public CompletableFuture<State> snapshot() {
        var loop = deps.loops().shardFor(ownerUuid());
        if (loop.inEventLoop()) return CompletableFuture.completedFuture(readState());
        return loop.submit(this::readState, 5, TimeUnit.SECONDS);
    }

    State readState() {
        return motion.snapshot(this, actionMachine.pose(), currentEquipment.slots().keySet());
    }

    private void playIfPresent(@Nullable String id, int priority) {
        if (id != null) playActionOnShard(id, priority);
    }

    private PetAction.Result playActionOnShard(String actionId, int priority) {
        if (!active.get()) return PetAction.Result.EXPIRED;
        return deps.actionCoordinator().start(actionMachine, actionId, definition().appearance().entityType(), priority);
    }

    @Override
    public CompletableFuture<Boolean> stopAction(PetAction.StopReason reason) {
        return deps.loops().shardFor(ownerUuid()).submit(() -> {
            if (!active.get() || !actionMachine.isRunning()) return false;
            actionMachine.stop(reason);
            return true;
        }, 5, TimeUnit.SECONDS);
    }

    @Override
    public void refreshNametag() {
        if (!active.get()) return;
        if (nametagSample == null) {
            ctx.nametag().refresh(ctx, deps, active);
            return;
        }
        if (nametagSample.pending()) return;
        Player owner = Bukkit.getPlayer(ownerUuid());
        if (owner == null) return;
        nametagSample.submit((task, retired) -> deps.scheduler().runOnEntity(owner, task, retired), () -> {
            if (active.get() && ctx.nametag().sampleOnOwnerThread(owner, deps.placeholders())) {
                ctx.nametag().publish(ctx, deps, active);
            }
        });
    }

    @Override
    public void refreshEquipment() {
        if (!active.get()) return;
        modelRefresh.submit(deps.loops().shardFor(ownerUuid()), () -> {
            if (!active.get()) return;
            currentSkin = desiredSkin;
            currentEquipment = desiredEquipment;
            pushPrimaryNode();
        });
    }

    @Override
    public void close() {
        if (!active.compareAndSet(true, false)) return;
        ctx.owner().pose().close();
        deps.loops().shardFor(ownerUuid()).dispose(this::dispose);
    }

    private void dispose() {
        if (lifetime != null) lifetime.close();
        if (tickRegistration != null) tickRegistration.close();
        if (nametagRegistration != null) nametagRegistration.close();
        try {
            actionMachine.stop(PetAction.StopReason.DESPAWNED);
        } finally {
            ctx.scene().close();
        }
    }

    private void pushPrimaryNode() {
        boolean mounted = mode == PetMode.HEAD_MOUNT;
        if (isDisplay) {
            var baseNode = PetSceneFactory.buildLivePrimarySpec(
                    ctx, deps, initVisuals, mounted, currentSkin, currentEquipment, null);
            actionMachine.prepareDisplay(baseNode);
            var publishNode = (activeVisual != null && activeVisual.hasDisplayOverride)
                    ? PetSceneFactory.buildLivePrimarySpec(
                            ctx, deps, initVisuals, mounted, currentSkin, currentEquipment, activeVisual)
                    : baseNode;
            ctx.scene().updateNode(0, publishNode);
            return;
        }
        var node = PetSceneFactory.buildLivePrimarySpec(
                ctx, deps, initVisuals, mounted, currentSkin, currentEquipment, activeVisual);
        ctx.scene().updateNode(0, node);
    }

    private boolean readOwnerPose() {
        return ctx.owner().pose().readPose(poseScratch)
                && ctx.scene().world().getUID().equals(poseScratch.worldId());
    }

    private void onShardTick(PetVisibilityPolicy policy) {
        if (active.get() && policy.endCombat(ownerUuid(), combatHidden)) refreshVisibility();
        if (!readOwnerPose()) return;
        long tick = ++tickCounter;
        if (tick == 1 && !actionMachine.isRunning()) playIfPresent(definition().behavior().defaultAction(), -1);
        stepGesturesAndAction();
        motion.tick(tick, poseScratch, actionFrame);
    }

    private void stepGesturesAndAction() {
        ActionTriggers triggers = deps.actionCoordinator().triggers();
        gestureDetector.step(triggers, poseScratch.x(), poseScratch.y(), poseScratch.z(),
                poseScratch.yaw(), poseScratch.pitch(), poseScratch.jumpSeq(),
                poseScratch.sneaking(), poseScratch.sprinting(), gliding,
                swimming, sleeping, riding, actionMachine.isRunning(), triggerSignal);
        if (triggerSignal.stopActionId != null && triggerSignal.stopInstance == actionMachine.sequence()) {
            actionMachine.stopIfMatches(triggerSignal.stopActionId, PetAction.StopReason.CANCELLED);
        }
        if (triggerSignal.startActionId != null) {
            var res = playActionOnShard(triggerSignal.startActionId, triggerSignal.priority);
            if (res == PetAction.Result.STARTED) {
                gestureDetector.started(triggerSignal, actionMachine.currentActionId(), actionMachine.sequence(), triggers);
            } else if (res == PetAction.Result.BLOCKED) {
                gestureDetector.rejected(triggerSignal);
            }
        } else if (triggerSignal.idleTriggered) {
            pickAndPlayIdle(triggers.idle());
        }
        actionMachine.tick(actionFrame);
        actionFrame.interpolate(motion.smoother);
    }

    private void pickAndPlayIdle(ActionTriggers.IdleTriggers idle) {
        var custom = ctx.template().idlePool();
        playIfPresent((custom.isEmpty() ? idle.defaultActions() : custom).pick(ThreadLocalRandom.current()), -1);
    }

    @Override public ActivePet pet() { return this; }
    @Override public CompiledPetTemplate template() { return ctx.template(); }
    @Override public SceneHandle scene() { return ctx.scene(); }
    @Override public PlayerSpatialService spatial() { return deps.spatial(); }
    @Override public PetsVisualConfig visualConfig() { return ctx.config().visual(); }
    @Override public ActionCoordinator actions() { return deps.actionCoordinator(); }
    @Override public UUID worldId() { return ctx.scene().world().getUID(); }
    @Override public double renderX() { return motion.lastSentX; }
    @Override public double renderY() { return motion.lastSentY; }
    @Override public double renderZ() { return motion.lastSentZ; }
    @Override public double ownerX() { return poseScratch.x(); }
    @Override public double ownerZ() { return poseScratch.z(); }
    @Override public float baseBodyYaw() { return motion.navOut.bodyYaw; }
    @Override public float basePitch() { return motion.navOut.pitch; }

    @Override
    public void notifyActionState(@Nullable String id, int priority) {
        if (id == null) gestureDetector.ended(actionMachine.sequence());
        this.currentActionId = id;
        this.currentActionPriority = id != null ? priority : 0;
    }

    @Override
    public void applyVisualOverrides(ActionVisualState state) {
        this.activeVisual = state;
        if (isDisplay) {
            ctx.scene().updateNode(0, PetSceneFactory.buildLivePrimarySpec(
                    ctx, deps, initVisuals, mode == PetMode.HEAD_MOUNT, currentSkin, currentEquipment, state));
            return;
        }
        pushPrimaryNode();
    }

    @Override
    public boolean fireActionStart(String actionId, PetAction.Category category) {
        if (Bukkit.getServer() == null || PetEvents.ActionStart.getHandlerList().getRegisteredListeners().length == 0) {
            return true;
        }
        return new PetEvents.ActionStart(this, actionId, category).callEvent();
    }

    @Override
    public void fireActionEnd(String actionId, PetAction.StopReason reason) {
        if (Bukkit.getServer() != null && PetEvents.ActionEnd.getHandlerList().getRegisteredListeners().length > 0) {
            new PetEvents.ActionEnd(this, actionId, reason).callEvent();
        }
    }

    void hideForCombat() {
        if (combatHidden.compareAndSet(false, true)) refreshVisibility();
    }

    boolean needsColorRefresh(Player player) {
        return ctx.config().core().nickname().allowMiniMessage()
                && ctx.nametag().allowsColor() != player.hasPermission("aetherpets.rename.color");
    }
}
