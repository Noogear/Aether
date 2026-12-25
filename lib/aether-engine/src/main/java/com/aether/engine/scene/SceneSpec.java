package com.aether.engine.scene;

import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.ActorAppearance.MobProfile;
import com.aether.engine.skin.ResolvedSkin;
import net.kyori.adventure.text.Component;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Display;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Immutable Java 25 {@code sealed} declarative specifications for virtual scene nodes (Display entities,
 * Interaction hitboxes, and virtual mobs/NPCs) reusing native Paper {@link Display.Billboard},
 * {@link ItemDisplay.ItemDisplayTransform}, Adventure {@link Component}, and JOML math.
 */
public sealed interface SceneSpec permits
        SceneSpec.TextNode,
        SceneSpec.ItemNode,
        SceneSpec.BlockNode,
        SceneSpec.HitboxNode,
        SceneSpec.MobNode,
        SceneSpec.MannequinNode {

    Vector3fc ZERO_VEC = new Vector3f(0.0F, 0.0F, 0.0F);
    Vector3fc UNIT_SCALE = new Vector3f(1.0F, 1.0F, 1.0F);
    Quaternionfc IDENTITY_QUAT = new Quaternionf();

    /**
     * Shared Display transform &amp; interpolation parameters (8 fields, keeping all node records &le; 8 parameters).
     * Separates matrix {@code translation}/{@code scale}/{@code rotation} interpolation ({@code interpolationTicks})
     * from entity position/rotation interpolation ({@code posRotInterpolationTicks}).
     */
    record DisplayTransform(
            Vector3fc localOffset,
            Vector3fc translation,
            Vector3fc scale,
            Quaternionfc rotation,
            Display.Billboard billboard,
            float viewRange,
            int interpolationTicks,
            int posRotInterpolationTicks
    ) {
        public static final DisplayTransform DEFAULT_CENTER =
                new DisplayTransform(ZERO_VEC, ZERO_VEC, UNIT_SCALE, IDENTITY_QUAT, Display.Billboard.CENTER, 1.0F, 2, 2);
        public static final DisplayTransform DEFAULT_FIXED =
                new DisplayTransform(ZERO_VEC, ZERO_VEC, UNIT_SCALE, IDENTITY_QUAT, Display.Billboard.FIXED, 1.0F, 2, 2);
        /** Aligned with vanilla LivingEntity 3-tick movement interpolation for mounted/following pet nametags. */
        public static final DisplayTransform MOB_FOLLOW_CENTER =
                new DisplayTransform(ZERO_VEC, ZERO_VEC, UNIT_SCALE, IDENTITY_QUAT, Display.Billboard.CENTER, 1.0F, 2, 3);

        /** Backwards-compatible 6-arg constructor sharing {@code interpolationTicks} for transform and pos/rot. */
        public DisplayTransform(
                Vector3fc localOffset, Vector3fc scale, Quaternionfc rotation,
                Display.Billboard billboard, float viewRange, int interpolationTicks
        ) {
            this(localOffset, ZERO_VEC, scale, rotation, billboard, viewRange, interpolationTicks, interpolationTicks);
        }

        public DisplayTransform {
            Objects.requireNonNull(localOffset, "localOffset");
            Objects.requireNonNull(translation, "translation");
            Objects.requireNonNull(scale, "scale");
            Objects.requireNonNull(rotation, "rotation");
            Objects.requireNonNull(billboard, "billboard");
            if (!Float.isFinite(viewRange) || viewRange < 0.0F) {
                throw new IllegalArgumentException("viewRange must be finite and >= 0: " + viewRange);
            }
            if (interpolationTicks < 0) {
                throw new IllegalArgumentException("interpolationTicks must be >= 0: " + interpolationTicks);
            }
            if (posRotInterpolationTicks < 0) {
                throw new IllegalArgumentException("posRotInterpolationTicks must be >= 0: " + posRotInterpolationTicks);
            }
        }

        public DisplayTransform withTranslation(Vector3fc next) { return new DisplayTransform(localOffset, next, scale, rotation, billboard, viewRange, interpolationTicks, posRotInterpolationTicks); }
        public DisplayTransform withScale(Vector3fc next) { return new DisplayTransform(localOffset, translation, next, rotation, billboard, viewRange, interpolationTicks, posRotInterpolationTicks); }
        public DisplayTransform withRotation(Quaternionfc next) { return new DisplayTransform(localOffset, translation, scale, next, billboard, viewRange, interpolationTicks, posRotInterpolationTicks); }
        public DisplayTransform withOffset(Vector3fc next) { return new DisplayTransform(next, translation, scale, rotation, billboard, viewRange, interpolationTicks, posRotInterpolationTicks); }
        public DisplayTransform withInterpolation(int tTicks, int prTicks) { return new DisplayTransform(localOffset, translation, scale, rotation, billboard, viewRange, tTicks, prTicks); }
    }

    /** TextDisplay formatting options covering opacity, default background, alignment, shadow, and see-through. */
    record TextStyle(
            int backgroundArgb,
            int lineWidth,
            byte textOpacity,
            boolean shadow,
            boolean seeThrough,
            boolean defaultBackground,
            TextDisplay.TextAlignment alignment
    ) {
        public static final byte DEFAULT_OPACITY = (byte) -1;
        public static final TextStyle DEFAULT = new TextStyle(
                0x40000000, 200, DEFAULT_OPACITY, true, false, false, TextDisplay.TextAlignment.CENTER
        );

        public TextStyle(int backgroundArgb, int lineWidth, boolean shadow, boolean seeThrough) {
            this(backgroundArgb, lineWidth, DEFAULT_OPACITY, shadow, seeThrough, false, TextDisplay.TextAlignment.CENTER);
        }

        public TextStyle { Objects.requireNonNull(alignment, "alignment"); }

        public TextStyle withBackgroundArgb(int nextArgb) { return new TextStyle(nextArgb, lineWidth, textOpacity, shadow, seeThrough, defaultBackground, alignment); }
        public TextStyle withLineWidth(int nextWidth) { return new TextStyle(backgroundArgb, nextWidth, textOpacity, shadow, seeThrough, defaultBackground, alignment); }
        public TextStyle withTextOpacity(byte nextOpacity) { return new TextStyle(backgroundArgb, lineWidth, nextOpacity, shadow, seeThrough, defaultBackground, alignment); }
        public TextStyle withShadow(boolean nextShadow) { return new TextStyle(backgroundArgb, lineWidth, textOpacity, nextShadow, seeThrough, defaultBackground, alignment); }
        public TextStyle withSeeThrough(boolean nextSeeThrough) { return new TextStyle(backgroundArgb, lineWidth, textOpacity, shadow, nextSeeThrough, defaultBackground, alignment); }
        public TextStyle withDefaultBackground(boolean nextDefaultBg) { return new TextStyle(backgroundArgb, lineWidth, textOpacity, shadow, seeThrough, nextDefaultBg, alignment); }
        public TextStyle withAlignment(TextDisplay.TextAlignment nextAlign) { return new TextStyle(backgroundArgb, lineWidth, textOpacity, shadow, seeThrough, defaultBackground, nextAlign); }
    }

    /** Relative local offset from the owning scene's anchor position. */
    Vector3fc localOffset();

    /** Optional virtual click/attack handler automatically routed through {@code ProtocolPipeline}. */
    default @Nullable Consumer<VirtualInteraction> interactionHandler() {
        return null;
    }

    /** Native MC 26.3 {@code TEXT_DISPLAY} hologram node supporting full Adventure {@link Component} styling. */
    record TextNode(Component text, DisplayTransform transform, TextStyle style, DisplayStyle displayStyle) implements SceneSpec {
        public TextNode(Component text, DisplayTransform transform, TextStyle style) {
            this(text, transform, style, DisplayStyle.DEFAULT);
        }

        public TextNode {
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(transform, "transform");
            Objects.requireNonNull(style, "style");
            Objects.requireNonNull(displayStyle, "displayStyle");
        }

        @Override public Vector3fc localOffset() { return transform.localOffset(); }
        public static TextNode simple(Component text) { return new TextNode(text, DisplayTransform.DEFAULT_CENTER, TextStyle.DEFAULT, DisplayStyle.DEFAULT); }
        public TextNode withText(Component nextText) { return new TextNode(nextText, transform, style, displayStyle); }
        public TextNode withDisplayStyle(DisplayStyle next) { return new TextNode(text, transform, style, next); }
    }

    /** Native MC 26.3 {@code ITEM_DISPLAY} node for floating shop icons, chest displays, and pet ornaments. */
    record ItemNode(
            ItemStack item,
            ItemDisplay.ItemDisplayTransform displayTransform,
            DisplayTransform transform,
            DisplayStyle displayStyle
    ) implements SceneSpec {
        public ItemNode(ItemStack item, ItemDisplay.ItemDisplayTransform displayTransform, DisplayTransform transform) {
            this(item, displayTransform, transform, DisplayStyle.DEFAULT);
        }

        public ItemNode {
            Objects.requireNonNull(item, "item");
            Objects.requireNonNull(displayTransform, "displayTransform");
            Objects.requireNonNull(transform, "transform");
            Objects.requireNonNull(displayStyle, "displayStyle");
        }

        @Override public Vector3fc localOffset() { return transform.localOffset(); }
        public static ItemNode floating(ItemStack item) { return new ItemNode(item, ItemDisplay.ItemDisplayTransform.GROUND, DisplayTransform.DEFAULT_FIXED, DisplayStyle.DEFAULT); }
        public ItemNode withDisplayStyle(DisplayStyle next) { return new ItemNode(item, displayTransform, transform, next); }
    }

    /** Native MC 26.3 {@code BLOCK_DISPLAY} node for dynamic structures, minions, and previews. */
    record BlockNode(BlockData blockData, DisplayTransform transform, DisplayStyle displayStyle) implements SceneSpec {
        public BlockNode(BlockData blockData, DisplayTransform transform) {
            this(blockData, transform, DisplayStyle.DEFAULT);
        }

        public BlockNode {
            Objects.requireNonNull(blockData, "blockData");
            Objects.requireNonNull(transform, "transform");
            Objects.requireNonNull(displayStyle, "displayStyle");
        }

        @Override public Vector3fc localOffset() { return transform.localOffset(); }
        public BlockNode withDisplayStyle(DisplayStyle next) { return new BlockNode(blockData, transform, next); }
    }

    /** Native MC 26.3 {@code INTERACTION} invisible click hitbox wired directly into {@code ProtocolPipeline}. */
    record HitboxNode(
            Vector3fc localOffset,
            float width,
            float height,
            boolean responsive,
            @Nullable Consumer<VirtualInteraction> interactionHandler
    ) implements SceneSpec {
        public HitboxNode {
            Objects.requireNonNull(localOffset, "localOffset");
            if (width <= 0.0F || height <= 0.0F) {
                throw new IllegalArgumentException("Hitbox dimensions must be positive");
            }
        }
    }

    /**
     * Unified virtual mob/actor node supporting any MC 26.3 {@link EntityType}, pre-compiled
     * {@link EntityStatePatch} base + overlay metadata, {@code Attributes.SCALE}, {@code Pose},
     * ArmorStand 6-limb rigs, equipment, and click handlers.
     */
    record MobNode(
            EntityType entityType,
            Vector3fc localOffset,
            MobProfile profile,
            @Nullable EntityStatePatch baseState,
            @Nullable EntityStatePatch stateOverlay,
            Map<EquipmentSlot, ItemStack> equipment,
            @Nullable Consumer<VirtualInteraction> interactionHandler
    ) implements SceneSpec {
        public MobNode {
            Objects.requireNonNull(entityType, "entityType");
            Objects.requireNonNull(localOffset, "localOffset");
            Objects.requireNonNull(profile, "profile");
            Objects.requireNonNull(equipment, "equipment");
            if (baseState != null && baseState.entityType() != entityType) {
                throw new IllegalArgumentException("baseState type " + baseState.entityType() + " != " + entityType);
            }
            if (stateOverlay != null && stateOverlay.entityType() != entityType) {
                throw new IllegalArgumentException("stateOverlay type " + stateOverlay.entityType() + " != " + entityType);
            }
            equipment = copyEquipment(equipment);
        }

        public static MobNode simple(EntityType entityType, @Nullable Component customName) {
            MobProfile p = customName != null ? MobProfile.DEFAULT.withCustomName(customName, true) : MobProfile.DEFAULT;
            return new MobNode(entityType, ZERO_VEC, p, null, null, Map.of(), null);
        }

        public static MobNode simple(
                EntityType entityType, Vector3fc localOffset, @Nullable Component customName,
                boolean customNameVisible, Map<EquipmentSlot, ItemStack> equipment,
                @Nullable Consumer<VirtualInteraction> interactionHandler
        ) {
            MobProfile p = MobProfile.DEFAULT.withCustomName(customName, customNameVisible);
            return new MobNode(entityType, localOffset, p, null, null, equipment, interactionHandler);
        }

        public MobNode withProfile(MobProfile nextProfile) {
            return new MobNode(entityType, localOffset, nextProfile, baseState, stateOverlay, equipment, interactionHandler);
        }

        public MobNode withOverlay(@Nullable EntityStatePatch nextOverlay) {
            return new MobNode(entityType, localOffset, profile, baseState, nextOverlay, equipment, interactionHandler);
        }

        public MobNode withEquipment(Map<EquipmentSlot, ItemStack> nextEquipment) {
            return new MobNode(entityType, localOffset, profile, baseState, stateOverlay, nextEquipment, interactionHandler);
        }
    }

    /**
     * Native MC 26.3 {@code MANNEQUIN} humanoid skin node delivering signed {@link ResolvedSkin}
     * profiles directly through {@code SynchedEntityData} with zero {@code PlayerInfo} / tablist pollution.
     */
    record MannequinNode(
            Vector3fc localOffset,
            @Nullable ResolvedSkin skin,
            MannequinStyle style,
            Map<EquipmentSlot, ItemStack> equipment,
            @Nullable Consumer<VirtualInteraction> interactionHandler
    ) implements SceneSpec {
        public MannequinNode {
            Objects.requireNonNull(localOffset, "localOffset");
            Objects.requireNonNull(style, "style");
            Objects.requireNonNull(equipment, "equipment");
            equipment = copyEquipment(equipment);
        }

        public MannequinNode withSkin(@Nullable ResolvedSkin nextSkin) {
            return new MannequinNode(localOffset, nextSkin, style, equipment, interactionHandler);
        }

        public MannequinNode withStyle(MannequinStyle nextStyle) {
            return new MannequinNode(localOffset, skin, nextStyle, equipment, interactionHandler);
        }

        public MannequinNode withEquipment(Map<EquipmentSlot, ItemStack> nextEquipment) {
            return new MannequinNode(localOffset, skin, style, nextEquipment, interactionHandler);
        }
    }

    /**
     * Returns an immutable equipment map; {@link Map#copyOf} returns the same instance in O(1) with zero
     * allocation when {@code source} is already an immutable map from a previous {@code with*()} call.
     */
    private static Map<EquipmentSlot, ItemStack> copyEquipment(Map<EquipmentSlot, ItemStack> source) {
        return source.isEmpty() ? Map.of() : Map.copyOf(source);
    }

    /** Returns the {@link DisplayTransform} for display-backed scene nodes. */
    default DisplayTransform displayTransformOf() {
        return switch (this) {
            case ItemNode item -> item.transform();
            case BlockNode block -> block.transform();
            case TextNode text -> text.transform();
            default -> throw new IllegalArgumentException("Expected display node");
        };
    }

    /** Returns an immutable display node copy with updated scale, rotation, and interpolation ticks. */
    default SceneSpec withDisplayTransform(Vector3fc scale, Quaternionfc rotation, int interpolationTicks) {
        Objects.requireNonNull(scale, "scale");
        Objects.requireNonNull(rotation, "rotation");
        DisplayTransform base = displayTransformOf();
        var pose = new DisplayTransform(base.localOffset(), base.translation(), new Vector3f(scale),
                new Quaternionf(rotation), base.billboard(), base.viewRange(), interpolationTicks,
                base.posRotInterpolationTicks());
        return switch (this) {
            case ItemNode item -> new ItemNode(item.item(), item.displayTransform(), pose, item.displayStyle());
            case BlockNode block -> new BlockNode(block.blockData(), pose, block.displayStyle());
            case TextNode text -> new TextNode(text.text(), pose, text.style(), text.displayStyle());
            default -> throw new IllegalArgumentException("Expected display node");
        };
    }
}
