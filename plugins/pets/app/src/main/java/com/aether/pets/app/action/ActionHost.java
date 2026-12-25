package com.aether.pets.app.action;

import com.aether.engine.scene.SceneSpec;
import com.aether.engine.scene.ActorAppearance;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetAction;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetAppearanceCompiler;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.appearance.SpeciesTraitCatalog;
import com.aether.pets.app.config.PetsVisualConfig;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

/**
 * Runtime host contract decoupling {@link ActionStateMachine} from concrete pet and preview
 * implementations so package dependencies remain strictly acyclic.
 */
public interface ActionHost {

    /** Mutable per-pet temporary visual overrides applied during an action and cleared on stop. */
    final class ActionVisualState {
        public @Nullable Pose pose;
        public SpeciesTraitCatalog.@Nullable PetTrait trait;
        public boolean elytraFlying;
        public final EnumMap<EquipmentSlot, ItemStack> tempEquipment = new EnumMap<>(EquipmentSlot.class);
        public boolean hasRigOverride;
        public ActorAppearance.@Nullable ArmorStandRig rigOverride;
        public boolean hasDisplayOverride;
        public final Vector3f displayScale = new Vector3f(1.0F, 1.0F, 1.0F);
        public final Quaternionf displayRotation = new Quaternionf();
        public int displayInterpTicks = -1;
        public boolean dirty;
        private @Nullable Map<ActionMotion, SceneSpec[]> frames;
        private @Nullable SceneSpec frame;
        private @Nullable SceneSpec base;

        void prepareDisplay(ActionHost host, SceneSpec node) {
            if (!(node instanceof SceneSpec.ItemNode || node instanceof SceneSpec.BlockNode)) {
                base = null;
                frame = null;
                if (frames != null) frames.clear();
                return;
            }
            if (node.equals(base) && frames != null) return;
            base = node;
            frame = null;
            var baseScale = node.displayTransformOf().scale();
            if (frames == null) frames = new java.util.IdentityHashMap<>();
            else frames.clear();
            for (var action : host.actions().catalog().byId().values()) {
                for (var motion : action.timeline().motions()) {
                    if (motion.kind() == ActionMotion.Kind.DISPLAY_GYRO) {
                        SceneSpec[] built = motion.displayFrames(node, baseScale);
                        if (built != null) frames.put(motion, built);
                    }
                }
            }
        }

        boolean advanceDisplay(ActionMotion motion, int tick) {
            if (frames == null || motion.kind() != ActionMotion.Kind.DISPLAY_GYRO) return false;
            SceneSpec[] arr = frames.get(motion);
            if (arr == null) return false;
            int index = motion.frameIndex(tick);
            if (index >= 0 && index < arr.length) {
                frame = arr[index];
                hasDisplayOverride = true;
                dirty = true;
            }
            return true;
        }

        void publish(ActionHost host) {
            SceneSpec pending = frame;
            frame = null;
            if (pending != null) host.scene().updateNode(0, pending);
            else host.applyVisualOverrides(this);
            dirty = false;
        }

        public void clear() {
            boolean hadState = pose != null || trait != null || elytraFlying
                    || !tempEquipment.isEmpty() || hasRigOverride || hasDisplayOverride;
            pose = null;
            trait = null;
            elytraFlying = false;
            tempEquipment.clear();
            hasRigOverride = false;
            rigOverride = null;
            hasDisplayOverride = false;
            displayScale.set(1.0F, 1.0F, 1.0F);
            displayRotation.identity();
            displayInterpTicks = -1;
            frame = base;
            dirty = hadState;
        }

        public Map<EquipmentSlot, ItemStack> tempEquipmentView() {
            return tempEquipment;
        }

        void applyTrait(ActionOp.TraitOp op, EntityType entityType) {
            if (op.reset()) {
                trait = null;
                elytraFlying = false;
                dirty = true;
            } else if (op.elytraFlying()) {
                elytraFlying = true;
                dirty = true;
            } else if (op.trait() != null && SpeciesTraitCatalog.supportsTrait(op.trait(), entityType)) {
                trait = op.trait();
                dirty = true;
            }
        }

        void applyEquip(ActionOp.EquipOp op, ActionCoordinator actions) {
            if (op.item() == null) {
                tempEquipment.remove(op.slot());
                dirty = true;
                return;
            }
            ItemStack stack = actions.item(op.item());
            if (stack != null && !EntityCapabilityTable.isAir(stack.getType())) {
                tempEquipment.put(op.slot(), stack);
                dirty = true;
            }
        }

        void applyLimb(ActionHost host, ActionOp.LimbPart part, float x, float y, float z) {
            if (host.template().definition().appearance().entityType() != EntityType.ARMOR_STAND) {
                return;
            }
            ActorAppearance.ArmorStandRig currentRig = rigOverride != null
                    ? rigOverride
                    : PetAppearanceCompiler.buildArmorStandRig(host.template().render().armorStandOptions(), host.visualConfig(), pose);
            Vector3f vec = new Vector3f(x, y, z);
            rigOverride = switch (part) {
                case HEAD -> currentRig.withHead(vec);
                case BODY -> currentRig.withBody(vec);
                case LEFT_ARM -> currentRig.withLeftArm(vec);
                case RIGHT_ARM -> currentRig.withRightArm(vec);
                case LEFT_LEG -> currentRig.withLeftLeg(vec);
                case RIGHT_LEG -> currentRig.withRightLeg(vec);
            };
            hasRigOverride = true;
            dirty = true;
        }

        void applyDisplay(ActionOp.DisplayOp op, float baseScale) {
            frame = op.reset() ? base : null;
            if (op.reset()) {
                hasDisplayOverride = false;
                displayInterpTicks = -1;
            } else {
                hasDisplayOverride = true;
                displayScale.set(baseScale * op.sx(), baseScale * op.sy(), baseScale * op.sz());
                var rotation = op.rotation();
                displayRotation.set(rotation.x(), rotation.y(), rotation.z(), rotation.w());
                displayInterpTicks = op.interpolationTicks();
            }
            dirty = true;
        }

        void applyDisplayGyro(float scale, float rotY, float rotW, int interp) {
            frame = null;
            hasDisplayOverride = true;
            displayScale.set(scale, scale, scale);
            displayRotation.set(0.0F, rotY, 0.0F, rotW);
            displayInterpTicks = interp;
            dirty = true;
        }
    }

    ActivePet pet();

    CompiledPetTemplate template();

    SceneHandle scene();

    PlayerSpatialService spatial();

    PetsVisualConfig visualConfig();

    ActionCoordinator actions();

    UUID worldId();

    double renderX();

    double renderY();

    double renderZ();

    double ownerX();

    double ownerZ();

    float baseBodyYaw();

    float basePitch();

    void applyVisualOverrides(ActionVisualState state);

    void notifyActionState(@Nullable String actionId, int priority);

    boolean fireActionStart(String actionId, PetAction.Category category);

    void fireActionEnd(String actionId, PetAction.StopReason reason);
}
