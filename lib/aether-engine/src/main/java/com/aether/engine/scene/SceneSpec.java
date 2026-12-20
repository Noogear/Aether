package com.aether.engine.scene;

import com.aether.engine.protocol.VirtualInteraction;
import net.kyori.adventure.text.Component;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Immutable Java 25 {@code sealed} declarative specifications for virtual scene nodes (Display entities,
 * Interaction hitboxes, and virtual mobs/NPCs) built directly on Adventure {@link Component} and JOML math.
 */
public sealed interface SceneSpec permits
        SceneSpec.TextNode,
        SceneSpec.ItemNode,
        SceneSpec.BlockNode,
        SceneSpec.HitboxNode,
        SceneSpec.MobNode {

    Vector3fc ZERO_VEC = new Vector3f(0.0F, 0.0F, 0.0F);
    Vector3fc UNIT_SCALE = new Vector3f(1.0F, 1.0F, 1.0F);
    Quaternionfc IDENTITY_QUAT = new Quaternionf();

    enum Billboard {
        FIXED((byte) 0),
        VERTICAL((byte) 1),
        HORIZONTAL((byte) 2),
        CENTER((byte) 3);

        private final byte protocolId;

        Billboard(byte protocolId) {
            this.protocolId = protocolId;
        }

        byte protocolId() {
            return protocolId;
        }
    }

    enum ItemTransform {
        NONE((byte) 0),
        THIRD_PERSON_LEFT((byte) 1),
        THIRD_PERSON_RIGHT((byte) 2),
        FIRST_PERSON_LEFT((byte) 3),
        FIRST_PERSON_RIGHT((byte) 4),
        HEAD((byte) 5),
        GUI((byte) 6),
        GROUND((byte) 7),
        FIXED((byte) 8);

        private final byte protocolId;

        ItemTransform(byte protocolId) {
            this.protocolId = protocolId;
        }

        byte protocolId() {
            return protocolId;
        }
    }

    /** Relative local offset from the owning scene's anchor position. */
    Vector3fc localOffset();

    /** Optional virtual click/attack handler automatically routed through {@code ProtocolIngress}. */
    default @Nullable Consumer<VirtualInteraction> interactionHandler() {
        return null;
    }

    /** Native MC 26.3 {@code TEXT_DISPLAY} hologram node supporting full Adventure {@link Component} styling. */
    record TextNode(
            Component text,
            Vector3fc localOffset,
            Vector3fc scale,
            Billboard billboard,
            int backgroundArgb,
            int lineWidth,
            boolean shadow,
            boolean seeThrough,
            float viewRange,
            int interpolationTicks
    ) implements SceneSpec {
        public TextNode {
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(localOffset, "localOffset");
            Objects.requireNonNull(scale, "scale");
            Objects.requireNonNull(billboard, "billboard");
        }

        public static TextNode simple(Component text) {
            return new TextNode(text, ZERO_VEC, UNIT_SCALE, Billboard.CENTER, 0x40000000, 200, true, false, 1.0F, 2);
        }

        public TextNode withText(Component nextText) {
            return new TextNode(nextText, localOffset, scale, billboard, backgroundArgb, lineWidth, shadow, seeThrough, viewRange, interpolationTicks);
        }
    }

    /** Native MC 26.3 {@code ITEM_DISPLAY} node for floating shop icons, chest displays, and pet ornaments. */
    record ItemNode(
            ItemStack item,
            ItemTransform transform,
            Vector3fc localOffset,
            Vector3fc scale,
            Quaternionfc rotation,
            Billboard billboard,
            float viewRange,
            int interpolationTicks
    ) implements SceneSpec {
        public ItemNode {
            Objects.requireNonNull(item, "item");
            Objects.requireNonNull(transform, "transform");
            Objects.requireNonNull(localOffset, "localOffset");
            Objects.requireNonNull(scale, "scale");
            Objects.requireNonNull(rotation, "rotation");
            Objects.requireNonNull(billboard, "billboard");
        }

        public static ItemNode floating(ItemStack item) {
            return new ItemNode(item, ItemTransform.GROUND, ZERO_VEC, UNIT_SCALE, IDENTITY_QUAT, Billboard.FIXED, 1.0F, 2);
        }
    }

    /** Native MC 26.3 {@code BLOCK_DISPLAY} node for dynamic structures, minions, and previews. */
    record BlockNode(
            BlockData blockData,
            Vector3fc localOffset,
            Vector3fc scale,
            Quaternionfc rotation,
            Billboard billboard,
            float viewRange,
            int interpolationTicks
    ) implements SceneSpec {
        public BlockNode {
            Objects.requireNonNull(blockData, "blockData");
            Objects.requireNonNull(localOffset, "localOffset");
            Objects.requireNonNull(scale, "scale");
            Objects.requireNonNull(rotation, "rotation");
            Objects.requireNonNull(billboard, "billboard");
        }
    }

    /** Native MC 26.3 {@code INTERACTION} invisible click hitbox wired directly into {@code ProtocolIngress}. */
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

    /** Native virtual entity node for pets, minions, and lightweight NPCs with optional equipment and click handler. */
    record MobNode(
            EntityType entityType,
            Vector3fc localOffset,
            @Nullable Component customName,
            boolean customNameVisible,
            boolean invisible,
            boolean glowing,
            Map<EquipmentSlot, ItemStack> equipment,
            @Nullable Consumer<VirtualInteraction> interactionHandler
    ) implements SceneSpec {
        public MobNode {
            Objects.requireNonNull(entityType, "entityType");
            Objects.requireNonNull(localOffset, "localOffset");
            Objects.requireNonNull(equipment, "equipment");
            if (!equipment.isEmpty()) {
                EnumMap<EquipmentSlot, ItemStack> copy = new EnumMap<>(EquipmentSlot.class);
                copy.putAll(equipment);
                equipment = Collections.unmodifiableMap(copy);
            } else {
                equipment = Map.of();
            }
        }
    }
}
