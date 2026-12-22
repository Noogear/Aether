package com.aether.pets.app.action;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.math.FastTrig;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.engine.scene.SceneSpec;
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
import com.aether.pets.app.appearance.SpeciesTraitCatalog;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.config.PetsVisualConfig;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.entity.Display;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Manages private viewer-filtered pet preview pedestals for {@code /apets action test}
 * supporting single-action playback and sequential showcase tours of all entity-compatible actions.
 */
public final class PetPreviewController implements AutoCloseable {

    private static final Key PREVIEW_HUD_KEY = Key.key("aetherpets", "preview");

    /** Grouped runtime dependencies shared by {@link PetPreviewController} and its sessions. */
    public record Deps(
            SceneEngine scenes, PlayerSpatialService spatial, ItemRegistry items,
            ShardedEventLoopGroup loops, ActionCoordinator actions,
            HudArbitrator hud, Supplier<PetsConfig> configSupplier
    ) {}

    private final Deps deps;
    private final MessageCatalog messages;
    private final ConcurrentHashMap<UUID, PreviewSession> sessions = new ConcurrentHashMap<>();

    public PetPreviewController(Deps deps, MessageCatalog messages) {
        this.deps = deps;
        this.messages = messages;
    }

    /** Spawns or replaces a private preview for {@code viewer} and plays {@code actionOrAll}. */
    public int startPreview(Player viewer, EntityType entityType, boolean baby, String actionOrAll) {
        UUID uid = viewer.getUniqueId();
        clearPreview(uid);
        CompiledPetTemplate tpl = syntheticTemplate(entityType, baby);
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
                TextTags.of("entity", entityType.name().toLowerCase()));
        SceneSpec.TextNode tag = new SceneSpec.TextNode(label,
                new SceneSpec.DisplayTransform(new Vector3f(0.0F, 0.9F, 0.0F), SceneSpec.ZERO_VEC,
                        new Vector3f(0.8F, 0.8F, 0.8F), SceneSpec.IDENTITY_QUAT, Display.Billboard.VERTICAL, 1.0F, 2, 2),
                SceneSpec.TextStyle.DEFAULT.withBackgroundArgb(0));
        SceneHandle handle = deps.scenes().spawnGroup(viewer.getWorld(), px, py, pz, facingYaw, 0.0F,
                List.of(primary, tag), 24.0D, p -> p.getUniqueId().equals(uid));
        handle.mountNodes(0, 1);

        List<String> queue = resolveQueue(entityType, actionOrAll);
        PreviewSession session = new PreviewSession(new Anchor(uid, px, py, pz, facingYaw), tpl, basePatch, handle, queue, vis);
        sessions.put(uid, session);
        session.bind();
        return queue.size();
    }

    public boolean hasPreview(UUID playerId) { return sessions.containsKey(playerId); }

    public @Nullable EntityType previewEntityType(UUID playerId) {
        PreviewSession s = sessions.get(playerId);
        return s != null ? s.tpl.definition().appearance().entityType() : null;
    }

    public void clearPreview(UUID playerId) {
        PreviewSession removed = sessions.remove(playerId);
        if (removed != null) {
            removed.close();
        }
    }

    @Override
    public void close() {
        for (UUID uid : List.copyOf(sessions.keySet())) {
            clearPreview(uid);
        }
    }

    private List<String> resolveQueue(EntityType type, String actionOrAll) {
        if (!"all".equalsIgnoreCase(actionOrAll)) {
            return List.of(actionOrAll);
        }
        var lists = deps.actions().actionsForEntity(type);
        List<String> all = new ArrayList<>(lists.speciesActions().size() + lists.generalActions().size());
        all.addAll(lists.speciesActions());
        all.addAll(lists.generalActions());
        return all;
    }

    private static CompiledPetTemplate syntheticTemplate(EntityType type, boolean baby) {
        AppearanceKind kind = switch (type) {
            case PLAYER, MANNEQUIN -> AppearanceKind.PLAYER;
            case ARMOR_STAND -> AppearanceKind.ARMOR_STAND;
            case ITEM_DISPLAY -> AppearanceKind.ITEM_DISPLAY;
            case BLOCK_DISPLAY -> AppearanceKind.BLOCK_DISPLAY;
            default -> AppearanceKind.MOB;
        };
        PetDefinition def = new PetDefinition(
                "preview:" + type.name().toLowerCase(), type.name(), "",
                new PetDefinition.AppearanceSpec(kind.name().toLowerCase(), type, baby, Map.of()),
                new PetDefinition.VisualSpec(0.9D, 0.0D, 0.0D, 0.0D, 0.0D, null),
                new PetDefinition.BehaviorSpec(false, 0.8F, 0.9F, List.of(), null),
                PetDefinition.MovementOverride.NONE
        );
        return new CompiledPetTemplate(
                def, kind, null, null, null, Map.of(),
                new PetTemplateLoader.DisplayOptions(Display.Billboard.FIXED,
                        org.bukkit.entity.ItemDisplay.ItemDisplayTransform.FIXED, 2, null, true, false),
                new PetTemplateLoader.ArmorStandOptions(true, true, null)
        );
    }

    private record Anchor(UUID ownerId, double x, double y, double z, float yaw) {}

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
        private int queueIdx;
        private int gapTicks;
        private boolean closed;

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

        void bind() {
            this.tickReg = deps.loops().registerTick(anchor.ownerId(), this::onTick);
            if (!queue.isEmpty()) {
                startAt(0);
            }
        }

        private void onTick() {
            if (closed || !handle.isAlive()) {
                return;
            }
            if (!machine.isRunning() && !queue.isEmpty()) {
                if (gapTicks > 0) {
                    gapTicks--;
                } else {
                    queueIdx = (queueIdx + 1) % queue.size();
                    startAt(queueIdx);
                }
            }
            machine.tick(frame);
            if (frame.shouldBlend) {
                smoother.beginBlend(4);
            }
            if (frame.active) {
                smoother.stepActive(frame.right, frame.up, frame.forward, frame.yaw, frame.pitch, frame.yaw);
            } else {
                smoother.stepRecover();
            }
            double rad = Math.toRadians(anchor.yaw());
            double sin = FastTrig.sin(rad);
            double cos = FastTrig.cos(rad);
            double wx = anchor.x() - cos * smoother.x() - sin * smoother.z();
            double wy = anchor.y() + smoother.y();
            double wz = anchor.z() - sin * smoother.x() + cos * smoother.z();
            handle.move(wx, wy, wz, anchor.yaw() + smoother.bodyYaw(), smoother.pitch(), anchor.yaw() + smoother.headYaw());
        }

        private void startAt(int idx) {
            String actionId = queue.get(idx);
            playAction(actionId);
            gapTicks = 12;
            if (queue.size() > 1) {
                deps.hud().setActionBar(anchor.ownerId(), PREVIEW_HUD_KEY, 80,
                        messages.render("preview.showcase-actionbar",
                                TextTags.of("current", String.valueOf(idx + 1),
                                        "total", String.valueOf(queue.size()), "action", actionId)),
                        4_000L);
            }
        }

        @Override public void close() {
            if (closed) {
                return;
            }
            closed = true;
            ResourceScope.Registration reg = tickReg;
            tickReg = null;
            if (reg != null) {
                reg.close();
            }
            deps.hud().clearActionBar(anchor.ownerId(), PREVIEW_HUD_KEY);
            machine.stop(PetAction.StopReason.DESPAWNED);
            handle.close();
        }

        @Override public ActivePet pet() { return this; }
        @Override public CompiledPetTemplate template() { return tpl; }
        @Override public SceneHandle scene() { return handle; }
        @Override public PlayerSpatialService spatial() { return deps.spatial(); }
        @Override public ItemRegistry items() { return deps.items(); }
        @Override public PetsVisualConfig visualConfig() { return visualConfig; }
        @Override public @Nullable EntityStatePatch traitPatch(EntityType t, SpeciesTraitCatalog.PetTrait tr) { return deps.actions().traitPatch(t, tr); }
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
            EntityStatePatch overlay = state.trait != null ? deps.actions().traitPatch(type, state.trait) : null;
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
        @Override public boolean isActive() { return !closed && handle.isAlive(); }
        @Override public double x() { return handle.x(); }
        @Override public double y() { return handle.y(); }
        @Override public double z() { return handle.z(); }
        @Override public float yaw() { return handle.yaw(); }
        @Override public float pitch() { return handle.pitch(); }
        @Override public @Nullable String currentActionId() { return currentActionId; }

        @Override
        public PetAction.Result playAction(String actionId) {
            ActionDslCompiler.CompiledAction compiled = deps.actions().findCompiled(actionId, tpl.definition().appearance().entityType());
            if (compiled != null) {
                return machine.startCompiled(compiled);
            }
            PetAction spi = deps.actions().findSpi(actionId);
            return spi != null ? machine.startSpi(spi) : PetAction.Result.NOT_FOUND;
        }

        @Override public void stopAction(PetAction.StopReason reason) { machine.stop(reason); }
        @Override public void refreshNametag() {}
        @Override public void refreshEquipment() {}
    }
}
