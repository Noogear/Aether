package com.aether.pets.app.action;

import com.aether.core.config.WeightedPool;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.math.FastTrig;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.TextTags;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetAppearanceCompiler;
import com.aether.pets.app.appearance.PetTemplateLoader;
import com.aether.pets.app.appearance.PetTemplateLoader.AppearanceKind;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.config.PetsVisualConfig;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.entity.Display;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Manages private viewer-filtered pet preview pedestals for {@code /apets action test}
 * supporting single-action playback and sequential showcase tours of all entity-compatible actions.
 */
public final class PetPreviewController implements AutoCloseable {


    /** Grouped runtime dependencies shared by {@link PetPreviewController} and its sessions. */
    public record Deps(
            SceneEngine scenes, PlayerSpatialService spatial,
            ShardedEventLoopGroup loops, ActionCoordinator actions,
            HudArbitrator hud, Supplier<PetsConfig> configSupplier,
            SessionRegistry sessions, SessionKey<AutoCloseable> previewSlot
    ) {}

    private final Deps deps;
    private final MessageCatalog messages;
    private volatile boolean retired;

    public PetPreviewController(Deps deps, MessageCatalog messages) {
        this.deps = deps;
        this.messages = messages;
    }

    /** Spawns or replaces a private preview for {@code viewer} and plays {@code actionOrAll}. */
    public int startPreview(Player viewer, EntityType entityType, boolean baby, String actionOrAll) {
        UUID uid = viewer.getUniqueId();
        List<String> queue = resolveQueue(entityType, actionOrAll);
        if (retired || queue.isEmpty()) return 0;
        return createPreview(viewer, entityType, baby, uid, queue);
    }

    private int createPreview(Player viewer, EntityType entityType, boolean baby, UUID uid, List<String> queue) {
        CompiledPetTemplate tpl = previewTemplate(entityType, baby);
        PetsVisualConfig vis = deps.configSupplier().get().visual();
        EntityStatePatch basePatch = (baby && tpl.kind() == AppearanceKind.MOB && EntityCapabilityTable.supportsBaby(entityType))
                ? PetAppearanceCompiler.buildBaseBuilder(tpl).compile(viewer.getWorld())
                : null;
        SceneSpec primary = PetAppearanceCompiler.buildPrimaryNode(
                tpl, new PetAppearanceCompiler.AppearanceRenderInput(
                        basePatch, null, null, Map.of(), null, 1.0D,
                        PetAppearanceCompiler.PoseOverride.NONE, PetAppearanceCompiler.DisplayOverride.NONE),
                vis, null
        );
        Component label = messages.render(baby ? "preview.nametag-baby" : "preview.nametag",
                TextTags.of("entity", entityType.name().toLowerCase(Locale.ROOT)));
        SceneSpec.TextNode tag = new SceneSpec.TextNode(label,
                new SceneSpec.DisplayTransform(new Vector3f(0.0F, 0.9F, 0.0F), SceneSpec.ZERO_VEC,
                        new Vector3f(0.8F, 0.8F, 0.8F), SceneSpec.IDENTITY_QUAT, Display.Billboard.VERTICAL, 1.0F, 2, 2),
                SceneSpec.TextStyle.DEFAULT.withBackgroundArgb(0));
        var anchor = anchor(viewer, uid);
        SceneHandle handle = deps.scenes().spawnOwned(uid, viewer.getWorld(), anchor.x(), anchor.y(), anchor.z(), anchor.yaw(), 0.0F,
                List.of(primary, tag), 24.0D, SceneEngine.INITIALLY_HIDDEN);
        var session = new PreviewSession(anchor, tpl, basePatch, handle, queue, vis);
        return activate(uid, session, handle, primary, queue.size());
    }

    private int activate(UUID uid, PreviewSession session, SceneHandle handle, SceneSpec primary, int count) {
        boolean published = false;
        try {
            if (retired) return 0;
            handle.mountNodes(0, 1);
            session.machine.prepareDisplay(primary);
            AetherSession playerSession = deps.sessions().findOrAttachSynthetic(uid);
            if (playerSession == null || retired) return 0;
            AutoCloseable[] displaced = new AutoCloseable[1];
            AutoCloseable installed = playerSession.update(deps.previewSlot(), prev -> {
                displaced[0] = prev;
                return session;
            });
            if (displaced[0] != null) closeSlot(displaced[0]);
            if (retired || installed != session) return 0;
            if (!session.bind()) return 0;
            published = true;
            return count;
        } finally {
            if (!published) {
                removeIfSame(uid, session);
                session.close();
            }
        }
    }

    public @Nullable ActivePet target(UUID viewer) {
        return findPreview(viewer);
    }

    public boolean hasPreview(UUID playerId) { return findPreview(playerId) != null; }

    public @Nullable EntityType previewEntityType(UUID playerId) {
        PreviewSession s = findPreview(playerId);
        return s != null ? s.tpl.definition().appearance().entityType() : null;
    }

    public void clearPreview(UUID playerId) {
        AetherSession playerSession = deps.sessions().find(playerId);
        AutoCloseable removed = playerSession != null ? playerSession.remove(deps.previewSlot()) : null;
        if (removed != null) closeSlot(removed);
    }

    @Override
    public void close() {
        retired = true;
        for (AetherSession playerSession : deps.sessions().onlineSnapshot()) {
            AutoCloseable removed = playerSession.remove(deps.previewSlot());
            if (removed != null) closeSlot(removed);
        }
    }

    private @Nullable PreviewSession findPreview(UUID playerId) {
        AetherSession s = deps.sessions().find(playerId);
        AutoCloseable value = s != null ? s.get(deps.previewSlot()) : null;
        return value instanceof PreviewSession p ? p : null;
    }

    private boolean removeIfSame(UUID playerId, PreviewSession expected) {
        AetherSession s = deps.sessions().find(playerId);
        if (s == null) return false;
        boolean[] removed = new boolean[1];
        s.update(deps.previewSlot(), cur -> {
            if (cur == expected) {
                removed[0] = true;
                return null;
            }
            return cur;
        });
        return removed[0];
    }

    private static void closeSlot(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ex) {
            System.getLogger(PetPreviewController.class.getName()).log(System.Logger.Level.WARNING, "Preview close failed", ex);
        }
    }

    private List<String> resolveQueue(EntityType type, String actionOrAll) {
        if ("special".equalsIgnoreCase(actionOrAll)) return deps.actions().actionsForEntity(type).speciesActions();
        if (!"all".equalsIgnoreCase(actionOrAll)) {
            return deps.actions().canExecute(actionOrAll, type) ? List.of(actionOrAll) : List.of();
        }
        var lists = deps.actions().actionsForEntity(type);
        List<String> all = new ArrayList<>(lists.speciesActions().size() + lists.generalActions().size());
        all.addAll(lists.speciesActions());
        all.addAll(lists.generalActions());
        return all;
    }

    private record Anchor(UUID ownerId, double x, double y, double z, float yaw, double sin, double cos) {
        Anchor(UUID id, double x, double y, double z, float yaw) {
            this(id, x, y, z, yaw, FastTrig.sin(Math.toRadians(yaw)), FastTrig.cos(Math.toRadians(yaw)));
        }
    }

    private final class PreviewSession implements ActionHost, ActivePet, AutoCloseable {
        private final Anchor anchor;
        private final CompiledPetTemplate tpl;
        private final @Nullable EntityStatePatch basePatch;
        private final SceneHandle handle;
        private final List<String> queue;
        private final PetsVisualConfig visualConfig;
        private final ActionStateMachine machine;
        private final ActionStateMachine.FrameOutput frame = new ActionStateMachine.FrameOutput();
        private final SceneInterpolation.PoseSmoother smoother = new SceneInterpolation.PoseSmoother();
        private volatile ResourceScope.@Nullable Registration tickReg;
        private volatile @Nullable String currentActionId;
        private int queueIdx = -1;
        private int ticks;
        private int currentLimitTicks;
        private boolean manual;
        private int gapTicks;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Key hudKey = Key.key("aetherpets", "preview/" + UUID.randomUUID());

        PreviewSession(
                Anchor anchor, CompiledPetTemplate tpl, @Nullable EntityStatePatch basePatch,
                SceneHandle handle, List<String> queue, PetsVisualConfig visualConfig
        ) {
            this.anchor = anchor;
            this.tpl = tpl;
            this.basePatch = basePatch;
            this.handle = handle;
            this.queue = queue;
            this.visualConfig = visualConfig;
            this.machine = new ActionStateMachine(this);
        }

        boolean bind() {
            var loop = deps.loops().shardFor(ownerUuid());
            return loop.tryExecute(() -> {
                if (closed.get()) return;
                tickReg = loop.registerTick(this::onTick);
                handle.setVisibilityFilter(player -> player.getUniqueId().equals(ownerUuid()));
            });
        }

        private void onTick() {
            if (closed.get()) return;
            if (!handle.isAlive()) {
                finishOnShard(PetAction.StopReason.DESPAWNED);
                return;
            }
            if (machine.isRunning() && currentLimitTicks > 0 && ++ticks >= currentLimitTicks) {
                machine.stop(PetAction.StopReason.COMPLETED);
            }
            if (!manual && !machine.isRunning()) {
                if (gapTicks > 0) {
                    gapTicks--;
                } else {
                    if (++queueIdx == queue.size()) {
                        finishOnShard(PetAction.StopReason.COMPLETED);
                        return;
                    }
                    startAt(queueIdx);
                }
            }
            advanceFrame();
        }

        private void advanceFrame() {
            machine.tick(frame);
            frame.interpolate(smoother);
            double sin = anchor.sin(), cos = anchor.cos();
            double wx = anchor.x() + FastTrig.localToWorldX(sin, cos, smoother.x(), smoother.z());
            double wy = anchor.y() + smoother.y();
            double wz = anchor.z() + FastTrig.localToWorldZ(sin, cos, smoother.x(), smoother.z());
            handle.move(wx, wy, wz, anchor.yaw() + smoother.bodyYaw(), smoother.pitch(), anchor.yaw() + smoother.headYaw());
        }

        private void startAt(int idx) {
            String actionId = queue.get(idx);
            ticks = 0;
            start(actionId);
            gapTicks = 12;
            if (queue.size() > 1) {
                deps.hud().setActionBar(anchor.ownerId(), hudKey, 80,
                        messages.render("preview.showcase-actionbar",
                                TextTags.of("current", String.valueOf(idx + 1),
                                        "total", String.valueOf(queue.size()), "action", actionId)),
                        4_000L);
            }
        }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            var loop = deps.loops().shardFor(ownerUuid());
            loop.dispose(() -> dispose(PetAction.StopReason.DESPAWNED));
        }

        private boolean finishOnShard(PetAction.StopReason reason) {
            if (!removeIfSame(ownerUuid(), this) || !closed.compareAndSet(false, true)) return false;
            dispose(reason);
            return true;
        }

        private void dispose(PetAction.StopReason reason) {
            var registration = tickReg;
            tickReg = null;
            if (registration != null) registration.close();
            try {
                machine.stop(reason);
            } finally {
                handle.close();
                deps.hud().clearActionBar(ownerUuid(), hudKey);
            }
        }

        @Override public ActivePet pet() { return this; }
        @Override public CompiledPetTemplate template() { return tpl; }
        @Override public SceneHandle scene() { return handle; }
        @Override public PlayerSpatialService spatial() { return deps.spatial(); }
        @Override public PetsVisualConfig visualConfig() { return visualConfig; }
        @Override public ActionCoordinator actions() { return deps.actions(); }
        @Override public UUID worldId() { return handle.world().getUID(); }
        @Override public double renderX() { return handle.x(); }
        @Override public double renderY() { return handle.y(); }
        @Override public double renderZ() { return handle.z(); }
        @Override public double ownerX() { return anchor.x(); }
        @Override public double ownerZ() { return anchor.z(); }
        @Override public float baseBodyYaw() { return anchor.yaw(); }
        @Override public float basePitch() { return 0.0F; }
        @Override public void notifyActionState(@Nullable String id, int priority) { this.currentActionId = id; }
        @Override public boolean fireActionStart(String id, PetAction.Category cat) { return true; }
        @Override public void fireActionEnd(String id, PetAction.StopReason r) {}

        @Override
        public void applyVisualOverrides(ActionVisualState state) {
            EntityType type = tpl.definition().appearance().entityType();
            EntityStatePatch overlay = deps.actions().overlay(type, state);
            byte extra = state.elytraFlying ? com.aether.engine.scene.ActorAppearance.ENTITY_FLAG_FALL_FLYING : (byte) 0;
            var po = new PetAppearanceCompiler.PoseOverride(state.pose, extra, state.rigOverride);
            var dOv = state.hasDisplayOverride
                    ? new PetAppearanceCompiler.DisplayOverride(null, new Vector3f(state.displayScale), new Quaternionf(state.displayRotation), state.displayInterpTicks)
                    : PetAppearanceCompiler.DisplayOverride.NONE;
            handle.updateNode(0, PetAppearanceCompiler.buildPrimaryNode(tpl,
                    new PetAppearanceCompiler.AppearanceRenderInput(basePatch, overlay, null, state.tempEquipmentView(), null, 1.0D, po, dOv),
                    visualConfig, null));
        }

        @Override public UUID ownerUuid() { return anchor.ownerId(); }
        @Override public PetDefinition definition() { return tpl.definition(); }
        @Override public PetMode mode() { return PetMode.COMFORT_HOVER; }
        @Override public boolean isActive() { return !closed.get() && handle.isAlive(); }
        @Override public double x() { return handle.x(); }
        @Override public double y() { return handle.y(); }
        @Override public double z() { return handle.z(); }
        @Override public float yaw() { return handle.yaw(); }
        @Override public float pitch() { return handle.pitch(); }
        @Override public @Nullable String currentActionId() { return currentActionId; }

        @Override
        public CompletableFuture<State> snapshot() {
            var loop = deps.loops().shardFor(ownerUuid());
            if (loop.inEventLoop()) return CompletableFuture.completedFuture(readState());
            return loop.submit(this::readState, 5, TimeUnit.SECONDS);
        }

        private State readState() {
            var pos = new Position(worldId(), x(), y(), z());
            return new State(pos, pos, handle.viewerIds(), mode(), Navigation.PREVIEW,
                    currentActionId, machine.pose(), java.util.Set.of());
        }

        @Override
        public CompletableFuture<PetAction.Result> playAction(String id) {
            return deps.loops().shardFor(ownerUuid()).submit(() -> {
                if (!isActive() || findPreview(ownerUuid()) != this) return PetAction.Result.EXPIRED;
                var status = start(id);
                if (status == PetAction.Result.STARTED) {
                    manual = true;
                    ticks = 0;
                }
                return status;
            }, 5, TimeUnit.SECONDS);
        }

        private PetAction.Result start(String actionId) {
            var compiled = deps.actions().catalog().find(actionId);
            currentLimitTicks = compiled == null ? 0 : (compiled.durationTicks() > 0 ? 0 : 45);
            return deps.actions().start(machine, actionId, definition().appearance().entityType(), -1);
        }

        @Override public CompletableFuture<Boolean> stopAction(PetAction.StopReason reason) {
            return deps.loops().shardFor(ownerUuid()).submit(() -> {
                if (reason != PetAction.StopReason.DESPAWNED && machine.isRunning()) {
                    machine.stop(reason);
                    return true;
                }
                return finishOnShard(reason);
            }, 5, TimeUnit.SECONDS);
        }
        @Override public void refreshNametag() {}
        @Override public void refreshEquipment() {}
    }

    private static Anchor anchor(Player viewer, UUID uid) {
        Location eye = viewer.getEyeLocation();
        var dir = eye.getDirection().setY(0.0D);
        if (dir.lengthSquared() < 1.0e-4D) {
            dir.setZ(1.0D);
        }
        dir.normalize();
        double px = eye.getX() + dir.getX() * 2.2D;
        double py = eye.getY() - 0.35D;
        double pz = eye.getZ() + dir.getZ() * 2.2D;
        float facingYaw = eye.getYaw() + 180.0F;
        return new Anchor(uid, px, py, pz, facingYaw);
    }

    static CompiledPetTemplate previewTemplate(EntityType type, boolean baby) {
        AppearanceKind kind = PetTemplateLoader.resolveKind("auto", type);
        String name = type.name().toLowerCase(Locale.ROOT);
        double scale = Math.min(0.9D, 1.7D / Math.max(0.1D, EntityStatePatch.defaultDimensions(type, baby).height()));
        PetDefinition def = new PetDefinition(
                "preview:" + name, type.name(), type.name(), "",
                new PetDefinition.AppearanceSpec(kind.name().toLowerCase(Locale.ROOT), type, baby, Map.of()),
                new PetDefinition.VisualSpec(scale, 0.0D, 0.0D, 0.0D, 0.0D, null),
                new PetDefinition.BehaviorSpec(false, 0.8F, 0.9F, List.of(), null),
                PetDefinition.MovementOverride.NONE
        );
        var display = new PetTemplateLoader.DisplayOptions(Display.Billboard.FIXED,
                ItemDisplay.ItemDisplayTransform.FIXED, 2, null, true, false, null);
        return new CompiledPetTemplate(def, kind, null, null, null, Map.of(), new PetTemplateLoader.RenderOptions(display,
                new PetTemplateLoader.ArmorStandOptions(true, true, null), PetAppearanceCompiler.prepare(kind, null, display)),
                WeightedPool.EMPTY
        );
    }

    static boolean limitReached(int ticks) { return ticks >= 45; }
}
