package com.aether.pets.app.pet;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.math.FastTrig;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.spatial.PlayerPose;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetEvents;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.action.ActionDslCompiler;
import com.aether.pets.app.action.ActionHost;
import com.aether.pets.app.action.ActionStateMachine;
import com.aether.pets.app.action.ActionTriggers;
import com.aether.pets.app.action.OwnerGestureDetector;
import com.aether.pets.app.appearance.PetTemplateLoader.AppearanceKind;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.appearance.SpeciesTraitCatalog;
import com.aether.pets.app.config.PetsVisualConfig;
import com.aether.pets.app.navigation.PetNavigator;
import org.bukkit.Bukkit;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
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
    private final SceneInterpolation.PoseSmoother smoother = new SceneInterpolation.PoseSmoother();
    private final PlayerPose poseScratch = new PlayerPose();
    private final PetNavigator.NavStepResult navOut = new PetNavigator.NavStepResult();
    private final ActionStateMachine actionMachine;
    private final ActionStateMachine.FrameOutput actionFrame = new ActionStateMachine.FrameOutput();
    private final OwnerGestureDetector gestureDetector = new OwnerGestureDetector();
    private final OwnerGestureDetector.TriggerSignal triggerSignal = new OwnerGestureDetector.TriggerSignal();
    private final AtomicBoolean probeInFlight = new AtomicBoolean(false);
    private final AtomicBoolean nametagSampleInFlight = new AtomicBoolean(false);
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final int phaseSeed;
    private final double primaryEyeHeight;
    private final boolean displayMountable;

    private volatile PetMode mode;
    private volatile @Nullable ResolvedSkin currentSkin;
    private volatile @Nullable String currentActionId;
    private volatile int currentActionPriority;
    private volatile PetEquipmentController.ResolvedEquipment currentEquipment;
    private volatile boolean sprinting, gliding, swimming, sleeping, riding;
    private volatile ResourceScope.@Nullable Registration tickRegistration;
    private ActionHost.@Nullable ActionVisualState activeVisual;
    private long tickCounter, lastForceSyncTick;
    private volatile double lastSentX, lastSentY, lastSentZ;
    private volatile float lastSentBodyYaw, lastSentPitch, lastSentHeadYaw;
    private boolean lastPerchedVisual, firstMove = true;

    ActivePetImpl(
            PetSceneFactory.SpawnContext ctx, PetSceneFactory.RuntimeDeps deps,
            PetSceneFactory.InitialVisuals initVisuals, PetMode initialMode, float primaryEyeHeight
    ) {
        this.ctx = ctx;
        this.deps = deps;
        this.initVisuals = initVisuals;
        this.mode = initialMode;
        this.primaryEyeHeight = primaryEyeHeight;
        this.currentSkin = initVisuals.skin();
        this.currentEquipment = initVisuals.equipment();
        this.phaseSeed = ctx.owner().uuid().hashCode() & 0xFF;
        AppearanceKind kind = ctx.template().kind();
        this.displayMountable = kind == AppearanceKind.ITEM_DISPLAY || kind == AppearanceKind.BLOCK_DISPLAY;
        var def = ctx.template().definition();
        var effectiveMove = ctx.config().runtime().movement().withOverrides(def.visual(), def.movement());
        this.navigator = new PetNavigator(ctx.scene().x(), ctx.scene().y(), ctx.scene().z(),
                effectiveMove, ctx.config().runtime().perch(), initialMode, displayMountable);
        this.navigator.setOwnerScale(ctx.owner().scale());
        this.navigator.snapTo(ctx.scene().x(), ctx.scene().y(), ctx.scene().z(), ctx.scene().yaw(), 0.0F);
        this.lastPerchedVisual = initialMode.isPerched();
        this.actionMachine = new ActionStateMachine(this);
    }

    void bindTick(ShardedEventLoopGroup loops) {
        this.tickRegistration = loops.registerTick(ctx.owner().uuid(), this::onShardTick);
        applyExternalMountForMode(mode);
    }

    void updateOwnerMotionFlags(boolean isSprinting, boolean isGliding) {
        this.sprinting = isSprinting;
        this.gliding = isGliding;
    }

    void updateOwnerStateFlags(boolean isSwimming, boolean isSleeping, boolean isRiding) {
        this.swimming = isSwimming;
        this.sleeping = isSleeping;
        this.riding = isRiding;
    }

    void triggerHurtImpulse(double damage) {
        deps.loops().executeFor(ctx.owner().uuid(), () -> playIfPresent(gestureDetector.onHurt(deps.actionCoordinator().triggers(), damage)));
    }

    void triggerAttackImpulse(boolean isSwing) {
        deps.loops().executeFor(ctx.owner().uuid(), () -> playIfPresent(gestureDetector.onAttack(deps.actionCoordinator().triggers(), isSwing)));
    }

    void triggerConsumeImpulse() {
        deps.loops().executeFor(ctx.owner().uuid(), () -> playIfPresent(gestureDetector.onConsume(deps.actionCoordinator().triggers())));
    }

    void refreshVisibility() { ctx.scene().refreshVisibility(); }

    void applyMode(PetMode nextMode) {
        if (!active.get() || this.mode == nextMode) {
            return;
        }
        this.mode = nextMode;
        navigator.setMode(nextMode, displayMountable);
        applyExternalMountForMode(nextMode);
        firstMove = true;
    }

    void applyLiveSkin(ResolvedSkin nextSkin) {
        if (active.get() && ctx.template().kind() == AppearanceKind.PLAYER) {
            this.currentSkin = nextSkin;
            pushPrimaryNode();
        }
    }

    void applyEquipment(PetEquipmentController.ResolvedEquipment nextEquip) {
        if (active.get()) {
            this.currentEquipment = nextEquip;
            pushPrimaryNode();
        }
    }

    void updateNametagState(@Nullable String nickname, boolean visible, @Nullable Player owner) {
        PetSceneFactory.pushNametag(ctx, deps.placeholders(), primaryEyeHeight, nickname, visible, owner);
    }

    CompiledPetTemplate templateRef() { return ctx.template(); }

    @Override public UUID ownerUuid() { return ctx.owner().uuid(); }
    @Override public PetDefinition definition() { return ctx.template().definition(); }
    @Override public PetMode mode() { return mode; }
    @Override public boolean isActive() { return active.get() && ctx.scene().isAlive(); }
    @Override public double x() { return lastSentX; }
    @Override public double y() { return lastSentY; }
    @Override public double z() { return lastSentZ; }
    @Override public float yaw() { return lastSentBodyYaw; }
    @Override public float pitch() { return lastSentPitch; }
    @Override public @Nullable String currentActionId() { return currentActionId; }

    int currentActionPriority() { return currentActionPriority; }

    @Override
    public PetAction.Result playAction(String actionId) {
        return PetSceneFactory.dispatchPlayAction(this, actionMachine, ctx, deps, active, actionId);
    }

    private void playIfPresent(@Nullable String actionId) {
        if (actionId != null) {
            playActionOnShard(actionId);
        }
    }

    private PetAction.Result playActionOnShard(String actionId) {
        if (!active.get()) {
            return PetAction.Result.BLOCKED;
        }
        EntityType type = ctx.template().definition().appearance().entityType();
        ActionDslCompiler.CompiledAction compiled = deps.actionCoordinator().findCompiled(actionId, type);
        if (compiled != null) {
            return actionMachine.startCompiled(compiled);
        }
        PetAction spi = deps.actionCoordinator().findSpi(actionId);
        return spi != null ? actionMachine.startSpi(spi) : PetAction.Result.NOT_FOUND;
    }

    @Override
    public void stopAction(PetAction.StopReason reason) {
        deps.loops().executeFor(ctx.owner().uuid(), () -> actionMachine.stop(reason));
    }

    @Override
    public void refreshNametag() {
        if (!active.get()) {
            return;
        }
        if (ctx.nametag().requiresPlaceholderSampling()) {
            Player owner = Bukkit.getPlayer(ctx.owner().uuid());
            if (owner != null && owner.isOnline()) {
                deps.scheduler().runOnEntity(owner, () -> {
                    if (active.get()) {
                        updateNametagState(ctx.nametag().nickname(), ctx.nametag().isVisible(), owner);
                    }
                }, null);
                return;
            }
        }
        updateNametagState(ctx.nametag().nickname(), ctx.nametag().isVisible(), null);
    }

    @Override
    public void refreshEquipment() {
        if (active.get()) {
            pushPrimaryNode();
        }
    }

    @Override
    public void close() {
        if (!active.compareAndSet(true, false)) {
            return;
        }
        ResourceScope.Registration reg = this.tickRegistration;
        this.tickRegistration = null;
        if (reg != null) {
            reg.close();
        }
        actionMachine.stop(PetAction.StopReason.DESPAWNED);
        ctx.scene().close();
    }

    private void applyExternalMountForMode(PetMode targetMode) {
        this.lastPerchedVisual = PetSceneFactory.applyExternalMount(ctx, targetMode, displayMountable);
        pushPrimaryNode();
    }

    private void pushPrimaryNode() {
        ctx.scene().updateNode(0, PetSceneFactory.buildLivePrimarySpec(
                ctx, deps, initVisuals, mode, lastPerchedVisual, displayMountable,
                currentSkin, currentEquipment, activeVisual));
    }

    private void onShardTick() {
        if (!active.get() || !ctx.scene().isAlive() || !deps.spatial().readPose(ctx.owner().uuid(), poseScratch)) {
            return;
        }
        UUID worldId = poseScratch.worldId();
        if (worldId == null || !worldId.equals(ctx.scene().world().getUID())) {
            return;
        }
        long tick = ++tickCounter;
        PetSceneFactory.refreshVoxelMaskAsync(ctx.scene(), navigator, deps.scheduler(), probeInFlight);
        if ((tick % 20L) == 0L) {
            PetSceneFactory.refreshDynamicNametagAsync(ctx, deps, primaryEyeHeight, nametagSampleInFlight, active);
        }
        stepGesturesAndAction();
        double rad = Math.toRadians(lastSentBodyYaw);
        double sin = FastTrig.sin(rad);
        double cos = FastTrig.cos(rad);
        double worldOffX = -cos * smoother.x() - sin * smoother.z();
        double worldOffY = smoother.y();
        double worldOffZ = -sin * smoother.x() + cos * smoother.z();
        if (actionFrame.blockingMovement) {
            navigator.stepFrozen(worldOffX, worldOffY, worldOffZ, navOut);
        } else {
            double hOff = ctx.template().definition().visual().heightOffset()
                    + ctx.config().core().settings().scale().defaultHeightOffset();
            navigator.step(tick, phaseSeed, poseScratch.x(), poseScratch.y(), poseScratch.z(),
                    ctx.owner().eyeHeight(), poseScratch.yaw(), poseScratch.pitch(),
                    sprinting || poseScratch.sprinting(), gliding, actionFrame.suppressBobbing,
                    hOff, worldOffX, worldOffY, worldOffZ, navOut);
        }
        syncPerchVisualTransition();
        dispatchMove(tick);
    }

    private void stepGesturesAndAction() {
        ActionTriggers triggers = deps.actionCoordinator().triggers();
        gestureDetector.step(triggers, poseScratch.x(), poseScratch.y(), poseScratch.z(),
                poseScratch.yaw(), poseScratch.pitch(), poseScratch.jumpSeq(),
                poseScratch.sneaking(), sprinting || poseScratch.sprinting(), gliding,
                swimming, sleeping, riding, actionMachine.isRunning(), triggerSignal);
        if (triggerSignal.stopActionId != null) {
            actionMachine.stopIfMatches(triggerSignal.stopActionId, PetAction.StopReason.CANCELLED);
        }
        if (triggerSignal.startActionId != null) {
            playActionOnShard(triggerSignal.startActionId);
        } else if (triggerSignal.idleTriggered) {
            pickAndPlayIdle(triggers.idle());
        }
        actionMachine.tick(actionFrame);
        if (actionFrame.shouldBlend) {
            smoother.beginBlend(4);
        }
        if (actionFrame.active) {
            smoother.stepActive(actionFrame.right, actionFrame.up, actionFrame.forward, actionFrame.yaw, actionFrame.pitch, actionFrame.yaw);
        } else {
            smoother.stepRecover();
        }
    }

    private void pickAndPlayIdle(ActionTriggers.IdleTriggers idle) {
        List<String> custom = ctx.template().definition().behavior().idleActions();
        playIfPresent(!custom.isEmpty()
                ? custom.get(ThreadLocalRandom.current().nextInt(custom.size()))
                : idle.defaultActions().pick(ThreadLocalRandom.current()));
    }

    private void syncPerchVisualTransition() {
        if (navOut.perchedActive == lastPerchedVisual) {
            return;
        }
        this.lastPerchedVisual = navOut.perchedActive;
        if (ctx.hitboxNodeIndex() >= 0) {
            ctx.scene().setNodeVisible(ctx.hitboxNodeIndex(), !navOut.perchedActive);
        }
        pushPrimaryNode();
    }

    private void dispatchMove(long tick) {
        if (shouldThrottleIdle(tick)) {
            return;
        }
        float tb = navOut.bodyYaw + smoother.bodyYaw();
        float tp = navOut.pitch + smoother.pitch();
        float th = navOut.headYaw + smoother.headYaw();
        boolean moved = hasMoved(tick);
        if (!moved && !hasTurned(tb, tp, th)) {
            return;
        }
        ctx.scene().move(navOut.renderX, navOut.renderY, navOut.renderZ, tb, tp, th);
        if (ctx.scene().externalVehicleEntityId() < 0 && ctx.hitboxNodeIndex() >= 0 && !navOut.perchedActive) {
            ctx.scene().moveNode(ctx.hitboxNodeIndex(), navOut.physicsX, navOut.physicsY, navOut.physicsZ);
        }
        recordPose(tick, moved, tb, tp, th);
    }

    private boolean shouldThrottleIdle(long tick) {
        int lodIdle = ctx.config().runtime().performance().lodIdleIntervalTicks();
        return lodIdle > 1 && !firstMove && !navOut.teleported && !navOut.perchedActive
                && !actionFrame.active && !smoother.isRecovering()
                && navigator.isIdle() && (tick % lodIdle) != 0L;
    }

    private void recordPose(long tick, boolean moved, float tb, float tp, float th) {
        lastSentX = navOut.renderX;
        lastSentY = navOut.renderY;
        lastSentZ = navOut.renderZ;
        lastSentBodyYaw = tb;
        lastSentPitch = tp;
        lastSentHeadYaw = th;
        firstMove = false;
        if (moved) {
            lastForceSyncTick = tick;
        }
    }

    private boolean hasMoved(long tick) {
        var perf = ctx.config().runtime().performance();
        double eps = perf.moveEpsilon();
        return firstMove || navOut.teleported
                || Math.abs(navOut.renderX - lastSentX) >= eps || Math.abs(navOut.renderY - lastSentY) >= eps
                || Math.abs(navOut.renderZ - lastSentZ) >= eps
                || (perf.forceTeleportIntervalTicks() > 0 && tick - lastForceSyncTick >= perf.forceTeleportIntervalTicks());
    }

    private boolean hasTurned(float tb, float tp, float th) {
        double eps = ctx.config().runtime().performance().rotationEpsilon();
        return firstMove || Math.abs(SceneInterpolation.angleDelta(lastSentBodyYaw, tb)) >= eps
                || Math.abs(SceneInterpolation.angleDelta(lastSentHeadYaw, th)) >= eps
                || Math.abs(tp - lastSentPitch) >= eps;
    }

    @Override public ActivePet pet() { return this; }
    @Override public CompiledPetTemplate template() { return ctx.template(); }
    @Override public SceneHandle scene() { return ctx.scene(); }
    @Override public PlayerSpatialService spatial() { return deps.spatial(); }
    @Override public ItemRegistry items() { return deps.items(); }
    @Override public PetsVisualConfig visualConfig() { return ctx.config().visual(); }
    @Override public @Nullable EntityStatePatch traitPatch(EntityType t, SpeciesTraitCatalog.PetTrait tr) { return deps.actionCoordinator().traitPatch(t, tr); }
    @Override public UUID worldId() { return ctx.scene().world().getUID(); }
    @Override public double renderX() { return lastSentX; }
    @Override public double renderY() { return lastSentY; }
    @Override public double renderZ() { return lastSentZ; }
    @Override public double ownerX() { return poseScratch.x(); }
    @Override public double ownerZ() { return poseScratch.z(); }
    @Override public float baseBodyYaw() { return navOut.bodyYaw; }
    @Override public float basePitch() { return navOut.pitch; }

    @Override
    public void notifyActionState(@Nullable String id, int priority) {
        this.currentActionId = id;
        this.currentActionPriority = id != null ? priority : 0;
    }

    @Override
    public void applyVisualOverrides(ActionVisualState state) {
        this.activeVisual = state;
        pushPrimaryNode();
    }

    @Override
    public boolean fireActionStart(String actionId, PetAction.Category category) {
        return Bukkit.getServer() == null || new PetEvents.ActionStart(this, actionId, category).callEvent();
    }

    @Override
    public void fireActionEnd(String actionId, PetAction.StopReason reason) {
        if (Bukkit.getServer() != null) {
            new PetEvents.ActionEnd(this, actionId, reason).callEvent();
        }
    }
}
