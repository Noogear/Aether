package com.aether.pets.app.appearance;

import com.aether.engine.item.ItemSpec;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.scene.ActorAppearance;
import com.aether.engine.scene.DisplayStyle;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.app.appearance.PetTemplateLoader.AppearanceKind;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.appearance.PetTemplateLoader.PetCatalog;
import com.aether.pets.app.config.PetsVisualConfig;
import com.aether.pets.app.config.WeightedPool;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Display;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.joml.Quaternionfc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Compiles {@link EntityStatePatch} base and sitting-overlay snapshots offline in one batch hop
 * and renders primary {@link SceneSpec} nodes across all 5 supported appearance archetypes.
 */
public final class PetAppearanceCompiler {

    /** Compiled immutable patch bundle tied to a {@link PetCatalog} revision. */
    public record CompiledPatchSet(
            Map<String, EntityStatePatch> basePatches,
            Map<EntityType, EntityStatePatch> sittingPatches
    ) {
        public static final CompiledPatchSet EMPTY = new CompiledPatchSet(Map.of(), Map.of());

        public @Nullable EntityStatePatch baseFor(String petId) {
            return basePatches.get(petId);
        }

        public @Nullable EntityStatePatch sittingFor(EntityType type) {
            return sittingPatches.get(type);
        }
    }

    /** Optional display-entity matrix and interpolation override driven by perch offsets or actions. */
    public record DisplayOverride(
            @Nullable Vector3fc translation,
            @Nullable Vector3fc scale,
            @Nullable Quaternionfc rotation,
            int interpolationTicks
    ) {
        /** Empty override preserving template display defaults. */
        public static final DisplayOverride NONE = new DisplayOverride(null, null, null, -1);

        public static DisplayOverride translationOnly(@Nullable Vector3fc translation) {
            return translation == null ? NONE : new DisplayOverride(translation, null, null, -1);
        }
    }

    /** Optional posture, extra entity flag bits, and armor-stand rig override applied during actions. */
    public record PoseOverride(
            @Nullable Pose pose,
            byte extraEntityFlags,
            ActorAppearance.@Nullable ArmorStandRig rigOverride
    ) {
        /** Empty override preserving default posture and rig. */
        public static final PoseOverride NONE = new PoseOverride(null, (byte) 0, null);

        public static PoseOverride ofPose(@Nullable Pose pose) {
            return pose == null ? NONE : new PoseOverride(pose, (byte) 0, null);
        }
    }

    /** Per-render visual overrides supplied to {@link #buildPrimaryNode}. */
    public record AppearanceRenderInput(
            @Nullable EntityStatePatch basePatch,
            @Nullable EntityStatePatch overlayPatch,
            @Nullable ResolvedSkin skin,
            Map<EquipmentSlot, ItemStack> equipment,
            @Nullable ItemStack displayItemOverride,
            double scaleMultiplier,
            PoseOverride poseOverride,
            DisplayOverride displayOverride
    ) {
        public AppearanceRenderInput(
                @Nullable EntityStatePatch basePatch,
                @Nullable EntityStatePatch overlayPatch,
                @Nullable ResolvedSkin skin,
                Map<EquipmentSlot, ItemStack> equipment,
                @Nullable ItemStack displayItemOverride,
                double scaleMultiplier,
                @Nullable Pose poseOverride,
                @Nullable Vector3fc translationOverride
        ) {
            this(basePatch, overlayPatch, skin, equipment, displayItemOverride, scaleMultiplier,
                    PoseOverride.ofPose(poseOverride), DisplayOverride.translationOnly(translationOverride));
        }
    }

    private PetAppearanceCompiler() {}

    /** Builds the base {@link EntityStatePatch.Builder} for a {@code MOB} template. */
    public static EntityStatePatch.Builder buildBaseBuilder(CompiledPetTemplate template) {
        var app = template.definition().appearance();
        EntityStatePatch.Builder builder = EntityStatePatch.builder(app.entityType())
                .silent(true)
                .noGravity(true)
                .invulnerable(true);
        if (app.baby() && EntityCapabilityTable.supportsBaby(app.entityType())) {
            builder.baby(true);
        }
        SpeciesTraitCatalog.applyProperties(builder, app.entityType(), app.properties());
        return builder;
    }

    private record PatchSlot(@Nullable String basePetId, @Nullable EntityType sittingType) {}

    /** Appends model patches and maps their contiguous slice after compilation. */
    public static java.util.function.Function<List<EntityStatePatch>, CompiledPatchSet> prepareCatalog(
            List<EntityStatePatch.CompileRequest> requests, PetCatalog catalog, Consumer<String> warningSink
    ) {
        int offset = requests.size();
        List<PatchSlot> slots = new ArrayList<>();
        EnumSet<EntityType> queuedSitting = EnumSet.noneOf(EntityType.class);
        for (var entry : catalog.byId().entrySet()) {
            CompiledPetTemplate tpl = entry.getValue();
            if (tpl.kind() != AppearanceKind.MOB) {
                continue;
            }
            EntityType type = tpl.definition().appearance().entityType();
            EntityStatePatch.Builder base = buildBaseBuilder(tpl).onWarning(warningSink);
            requests.add(base.toRequest());
            slots.add(new PatchSlot(entry.getKey(), null));
            if (!queuedSitting.contains(type)) {
                var sitFn = SpeciesTraitCatalog.sittingOverlay(type);
                if (sitFn != null) {
                    EntityStatePatch.Builder overlay = EntityStatePatch.builder(type).onWarning(warningSink);
                    sitFn.accept(overlay);
                    requests.add(overlay.toOverlayRequest(base));
                    slots.add(new PatchSlot(null, type));
                    queuedSitting.add(type);
                }
            }
        }
        return patches -> indexCompiledPatches(patches.subList(offset, offset + slots.size()), slots);
    }

    /** Builds the primary {@link SceneSpec} node for {@code template} with active overrides applied. */
    public static SceneSpec buildPrimaryNode(
            CompiledPetTemplate template,
            AppearanceRenderInput input,
            PetsVisualConfig visualConfig,
            @Nullable Consumer<VirtualInteraction> interactionHandler
    ) {
        double scale = Math.max(0.05D, template.definition().visual().scale() * input.scaleMultiplier());
        var disp = template.render().displayOptions();
        return switch (template.kind()) {
            case PLAYER -> buildMannequin(input, scale, disp.visible(), disp.glowing(), interactionHandler);
            case ARMOR_STAND -> buildArmorStand(template, input, visualConfig, scale, interactionHandler);
            case ITEM_DISPLAY -> buildItemDisplay(template, input, scale);
            case BLOCK_DISPLAY -> buildBlockDisplay(template, input, scale);
            case MOB -> buildMob(template, input, scale, interactionHandler);
        };
    }

    /** Returns the effective eye height in blocks for {@code template}, honoring compiled patch dimensions. */
    public static float eyeHeightOf(CompiledPetTemplate template, @Nullable EntityStatePatch basePatch) {
        if (template.render().displayOptions().eyeHeight() != null) return template.render().displayOptions().eyeHeight();
        if (basePatch != null) {
            return basePatch.eyeHeight();
        }
        var app = template.definition().appearance();
        return EntityStatePatch.defaultDimensions(app.entityType(), app.baby()).eyeHeight();
    }

    private static CompiledPatchSet indexCompiledPatches(List<EntityStatePatch> patches, List<PatchSlot> slots) {
        Map<String, EntityStatePatch> baseMap = new LinkedHashMap<>(slots.size());
        Map<EntityType, EntityStatePatch> sitMap = new EnumMap<>(EntityType.class);
        int count = Math.min(patches.size(), slots.size());
        for (int i = 0; i < count; i++) {
            PatchSlot slot = slots.get(i);
            EntityStatePatch patch = patches.get(i);
            if (slot.basePetId() != null) {
                baseMap.put(slot.basePetId(), patch);
            } else if (slot.sittingType() != null) {
                sitMap.put(slot.sittingType(), patch);
            }
        }
        return new CompiledPatchSet(Map.copyOf(baseMap), Map.copyOf(sitMap));
    }

    private static SceneSpec buildMannequin(
            AppearanceRenderInput input, double scale, boolean visible, boolean glowing,
            @Nullable Consumer<VirtualInteraction> interactionHandler
    ) {
        PoseOverride po = input.poseOverride();
        boolean elytra = (po.extraEntityFlags() & ActorAppearance.ENTITY_FLAG_FALL_FLYING) != 0;
        Pose pose = po.pose() != null ? po.pose() : (elytra ? Pose.FALL_FLYING : Pose.STANDING);
        ActorAppearance.MannequinStyle style = ActorAppearance.MannequinStyle.DEFAULT
                .withScale(scale)
                .withPose(pose)
                .withVisualFlags(!visible, glowing, false)
                .withFallFlying(elytra);
        if (po.extraEntityFlags() != 0) {
            style = style.withEntityFlags((byte) (style.entityFlags() | po.extraEntityFlags()));
        }
        return new SceneSpec.MannequinNode(
                SceneSpec.ZERO_VEC, input.skin(), style, input.equipment(), interactionHandler
        );
    }

    private static SceneSpec buildArmorStand(
            CompiledPetTemplate template,
            AppearanceRenderInput input,
            PetsVisualConfig visualConfig,
            double scale,
            @Nullable Consumer<VirtualInteraction> interactionHandler
    ) {
        var stand = template.render().armorStandOptions();
        PoseOverride po = input.poseOverride();
        ActorAppearance.ArmorStandRig rig = po.rigOverride() != null
                ? po.rigOverride()
                : buildArmorStandRig(stand, visualConfig, po.pose());
        var disp = template.render().displayOptions();
        ActorAppearance.MobProfile profile = ActorAppearance.MobProfile.DEFAULT
                .withScale(scale)
                .withArmorStandRig(rig)
                .withFlags(!disp.visible(), disp.glowing(), false);
        if (po.extraEntityFlags() != 0) {
            profile = profile.withEntityFlags((byte) (profile.entityFlags() | po.extraEntityFlags()));
        }
        return new SceneSpec.MobNode(
                EntityType.ARMOR_STAND, SceneSpec.ZERO_VEC, profile, null, null, input.equipment(), interactionHandler
        );
    }

    /** Builds the base {@link ActorAppearance.ArmorStandRig} for a posture preset and template flags. */
    public static ActorAppearance.ArmorStandRig buildArmorStandRig(
            PetTemplateLoader.ArmorStandOptions stand, PetsVisualConfig visualConfig, @Nullable Pose poseOverride
    ) {
        var poses = visualConfig.visual().armorStandPoses();
        PetsVisualConfig.ArmorStandPose pose = switch (poseOverride) {
            case SITTING -> poses.sitting();
            case SNEAKING -> poses.crouching();
            case SLEEPING -> poses.sleeping();
            case null, default -> poses.standing();
        };
        byte rigFlags = ActorAppearance.ArmorStandRig.FLAG_NO_BASEPLATE;
        if (stand.small()) {
            rigFlags |= ActorAppearance.ArmorStandRig.FLAG_SMALL;
        }
        if (stand.arms()) {
            rigFlags |= ActorAppearance.ArmorStandRig.FLAG_ARMS;
        }
        boolean useMarker = stand.marker() != null
                ? stand.marker()
                : visualConfig.interaction().hitbox().mode() == PetsVisualConfig.HitboxMode.INTERACTION_ENTITY;
        if (useMarker) {
            rigFlags |= ActorAppearance.ArmorStandRig.FLAG_MARKER;
        }
        return new ActorAppearance.ArmorStandRig(
                toVec(pose.head()), toVec(pose.body()), toVec(pose.leftArm()),
                toVec(pose.rightArm()), toVec(pose.leftLeg()), toVec(pose.rightLeg()), rigFlags
        );
    }

    private static SceneSpec buildItemDisplay(CompiledPetTemplate template, AppearanceRenderInput input, double scale) {
        ItemStack displayItem = input.displayItemOverride();
        if (displayItem == null) displayItem = template.render().assets().item();
        var disp = template.render().displayOptions();
        return new SceneSpec.ItemNode(
                displayItem, disp.itemTransform(), buildDisplayTransform(disp, input.displayOverride(), scale),
                DisplayStyle.DEFAULT.withGlowing(disp.glowing())
        );
    }

    private static SceneSpec buildBlockDisplay(CompiledPetTemplate template, AppearanceRenderInput input, double scale) {
        var disp = template.render().displayOptions();
        BlockData blockData = template.render().assets().block();
        return new SceneSpec.BlockNode(
                blockData, buildDisplayTransform(disp, input.displayOverride(), scale),
                DisplayStyle.DEFAULT.withGlowing(disp.glowing())
        );
    }

    private static SceneSpec.DisplayTransform buildDisplayTransform(
            PetTemplateLoader.DisplayOptions disp, DisplayOverride ov, double scale
    ) {
        Vector3fc trans = ov.translation() != null ? ov.translation() : SceneSpec.ZERO_VEC;
        Vector3fc scaleVec = ov.scale() != null ? ov.scale() : new Vector3f((float) scale, (float) scale, (float) scale);
        Quaternionfc rot = ov.rotation() != null ? ov.rotation() : SceneSpec.IDENTITY_QUAT;
        int interp = ov.interpolationTicks() >= 0 ? ov.interpolationTicks() : disp.interpolationDuration();
        return new SceneSpec.DisplayTransform(
                SceneSpec.ZERO_VEC, trans, scaleVec, rot, disp.billboard(), 1.0F, interp, disp.interpolationDuration()
        );
    }

    private static SceneSpec buildMob(
            CompiledPetTemplate template,
            AppearanceRenderInput input,
            double scale,
            @Nullable Consumer<VirtualInteraction> interactionHandler
    ) {
        var disp = template.render().displayOptions();
        PoseOverride po = input.poseOverride();
        EntityType type = template.definition().appearance().entityType();
        Pose pose = po.pose() != null && EntityCapabilityTable.isPoseSupported(type, po.pose())
                ? po.pose() : null;
        ActorAppearance.MobProfile profile = ActorAppearance.MobProfile.DEFAULT
                .withScale(scale)
                .withPose(pose)
                .withFlags(!disp.visible(), disp.glowing(), false);
        if (po.extraEntityFlags() != 0) {
            profile = profile.withEntityFlags((byte) (profile.entityFlags() | po.extraEntityFlags()));
        }
        return new SceneSpec.MobNode(
                type, SceneSpec.ZERO_VEC, profile, input.basePatch(), input.overlayPatch(), input.equipment(), interactionHandler
        );
    }

    private static Vector3fc toVec(PetsVisualConfig.Vec3f v) {
        return new Vector3f(v.x(), v.y(), v.z());
    }

    /** Read-only base payload prepared before any transform is animated. */
    public record DisplayAssets(@Nullable ItemStack item, @Nullable BlockData block) {
        public static final DisplayAssets NONE = new DisplayAssets(null, null);
    }

    public static DisplayAssets prepare(PetTemplateLoader.AppearanceKind kind, @Nullable ItemSpec item,
            PetTemplateLoader.DisplayOptions display) {
        if (Bukkit.getServer() == null) return DisplayAssets.NONE;
        return switch (kind) {
            case ITEM_DISPLAY -> new DisplayAssets(item == null ? ItemStack.of(Material.AMETHYST_CLUSTER) : item.build(null), null);
            case BLOCK_DISPLAY -> new DisplayAssets(null, display.blockStateSpec() == null
                    ? Material.AMETHYST_BLOCK.createBlockData() : Bukkit.createBlockData(display.blockStateSpec()));
            default -> DisplayAssets.NONE;
        };
    }

    public static CompiledPetTemplate previewTemplate(EntityType type, boolean baby) {
        AppearanceKind kind = PetTemplateLoader.resolveKind("auto", type);
        PetDefinition def = new PetDefinition(
                "preview:" + type.name().toLowerCase(), type.name(), type.name(), "",
                new PetDefinition.AppearanceSpec(kind.name().toLowerCase(), type, baby, Map.of()),
                new PetDefinition.VisualSpec(Math.min(0.9D, 1.7D / Math.max(0.1D, EntityStatePatch.defaultDimensions(type, baby).height())), 0.0D, 0.0D, 0.0D, 0.0D, null),
                new PetDefinition.BehaviorSpec(false, 0.8F, 0.9F, List.of(), null),
                PetDefinition.MovementOverride.NONE
        );
        var display = new PetTemplateLoader.DisplayOptions(Display.Billboard.FIXED,
                        org.bukkit.entity.ItemDisplay.ItemDisplayTransform.FIXED, 2, null, true, false, null);
        return new CompiledPetTemplate(def, kind, null, null, null, Map.of(), new PetTemplateLoader.RenderOptions(display,
                new PetTemplateLoader.ArmorStandOptions(true, true, null), PetAppearanceCompiler.prepare(kind, null, display)), WeightedPool.EMPTY
        );
    }
}
