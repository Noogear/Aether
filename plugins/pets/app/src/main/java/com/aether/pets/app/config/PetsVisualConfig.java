package com.aether.pets.app.config;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Interaction hitbox, equipment filter, nametag styling, and default armor-stand pose configuration.
 */
public record PetsVisualConfig(
        InteractionConfig interaction,
        NametagConfig nametag,
        VisualConfig visual
) {
    /** Clickable hitbox routing strategy. */
    public enum HitboxMode { INTERACTION_ENTITY, NATIVE, NONE }

    /** Equipment handling mode controlling whether player items are consumed. */
    public enum EquipMode { COSMETIC, PHYSICAL }

    /** Single-precision 3D Euler angle vector in degrees. */
    public record Vec3f(float x, float y, float z) {
        public static final Vec3f ZERO = new Vec3f(0.0F, 0.0F, 0.0F);
    }

    /** Click hitbox mode and default bounding dimensions. */
    public record HitboxConfig(HitboxMode mode, float defaultWidth, float defaultHeight) {
        public static final HitboxConfig DEFAULT = new HitboxConfig(HitboxMode.INTERACTION_ENTITY, 0.8F, 0.9F);
    }

    /** Equipment toggle, consumption mode, and sneak requirement. */
    public record EquipConfig(boolean enabled, EquipMode mode, boolean requireSneak) {
        public static final EquipConfig DEFAULT = new EquipConfig(true, EquipMode.COSMETIC, true);
    }

    /** Item filter rules preventing accidental equipment loss. */
    public record EquipFilterConfig(
            PetsCoreConfig.FilterMode mode,
            List<String> materials,
            boolean blockNamedItems,
            boolean blockEnchantedItems,
            boolean blockCustomItems,
            String unequipMaterial,
            boolean allowCustomHats
    ) {
        public static final EquipFilterConfig DEFAULT = new EquipFilterConfig(
                PetsCoreConfig.FilterMode.BLACK_LIST, List.of(), false, false, false, "SHEARS", true
        );

        public EquipFilterConfig {
            materials = List.copyOf(materials);
        }
    }

    /** Pet interaction, debounce, and equipment settings. */
    public record InteractionConfig(
            HitboxConfig hitbox,
            long debounceMs,
            boolean sneakRightClickMenu,
            EquipConfig equip,
            EquipFilterConfig filter,
            String equipSound,
            String unequipSound
    ) {
        public static final InteractionConfig DEFAULT = new InteractionConfig(
                HitboxConfig.DEFAULT, 150L, true, EquipConfig.DEFAULT, EquipFilterConfig.DEFAULT,
                "item.armor.equip_generic;0.75;1.15", "entity.sheep.shear;0.7;1.2"
        );
    }

    /** Visual flags for floating {@code TextDisplay} nametags. */
    public record NametagVisual(String backgroundColor, int textOpacity, boolean shadow, boolean seeThrough) {
        public static final NametagVisual DEFAULT = new NametagVisual("transparent", -1, true, false);
    }

    /** Nametag scale lower bound and bonus added atop pet scale. */
    public record NametagScale(float minScale, float scaleBonus) {
        public static final NametagScale DEFAULT = new NametagScale(0.5F, 0.25F);
    }

    /** Vertical nametag offsets for standard and marker-mode pets. */
    public record NametagOffsets(float yOffset, float markerYOffset) {
        public static final NametagOffsets DEFAULT = new NametagOffsets(0.25F, 0.65F);
    }

    /** Floating pet nametag template and rendering settings. */
    public record NametagConfig(
            String format,
            boolean applyWithoutNickname,
            Display.Billboard billboard,
            int lineWidth,
            NametagVisual visual,
            NametagScale scale,
            NametagOffsets offsets
    ) {
        public static final NametagConfig DEFAULT = new NametagConfig(
                "<gradient:#7dd3fc:#c084fc>{pet.nickname}</gradient>", true, Display.Billboard.VERTICAL, 200,
                NametagVisual.DEFAULT, NametagScale.DEFAULT, NametagOffsets.DEFAULT
        );

        public NametagConfig {
            Objects.requireNonNull(billboard, "billboard");
        }
    }

    /** Six-joint armor-stand pose preset in degrees. */
    public record ArmorStandPose(
            Vec3f head, Vec3f body, Vec3f leftArm, Vec3f rightArm, Vec3f leftLeg, Vec3f rightLeg
    ) {
        public static final ArmorStandPose STANDING = new ArmorStandPose(
                Vec3f.ZERO, Vec3f.ZERO, new Vec3f(-10, 0, -10), new Vec3f(-15, 0, 10),
                new Vec3f(-1, 0, -1), new Vec3f(1, 0, 1)
        );
        public static final ArmorStandPose SITTING = new ArmorStandPose(
                new Vec3f(5, 0, 0), Vec3f.ZERO, new Vec3f(-45, 0, -10), new Vec3f(-45, 0, 10),
                new Vec3f(-80, -12, 0), new Vec3f(-80, 12, 0)
        );
        public static final ArmorStandPose CROUCHING = new ArmorStandPose(
                new Vec3f(18, 0, 0), new Vec3f(15, 0, 0), new Vec3f(-45, 0, -10), new Vec3f(-45, 0, 10),
                new Vec3f(-80, -12, 0), new Vec3f(-80, 12, 0)
        );
        public static final ArmorStandPose SLEEPING = new ArmorStandPose(
                new Vec3f(75, 0, 0), new Vec3f(80, 0, 0), new Vec3f(65, 0, -5), new Vec3f(65, 0, 5),
                new Vec3f(75, 0, -2), new Vec3f(75, 0, 2)
        );
    }

    /** Default armor-stand poses keyed by semantic posture. */
    public record ArmorStandPoses(
            ArmorStandPose standing, ArmorStandPose sitting, ArmorStandPose crouching, ArmorStandPose sleeping
    ) {
        public static final ArmorStandPoses DEFAULT = new ArmorStandPoses(
                ArmorStandPose.STANDING, ArmorStandPose.SITTING, ArmorStandPose.CROUCHING, ArmorStandPose.SLEEPING
        );
    }

    /** Display transform, interpolation duration, particle speed, and armor-stand posture presets. */
    public record VisualConfig(
            ItemDisplay.ItemDisplayTransform itemDisplayTransform,
            int displayInterpolationDuration,
            float particleSpeed,
            ArmorStandPoses armorStandPoses
    ) {
        public static final VisualConfig DEFAULT = new VisualConfig(
                ItemDisplay.ItemDisplayTransform.FIXED, 2, 0.02F, ArmorStandPoses.DEFAULT
        );

        public VisualConfig {
            Objects.requireNonNull(itemDisplayTransform, "itemDisplayTransform");
        }
    }

    private static final YamlCodec<Vec3f> VEC3F_CODEC = YamlCodec.record(
            YamlCodec.FLOAT.optional("x", 0.0F),
            YamlCodec.FLOAT.optional("y", 0.0F),
            YamlCodec.FLOAT.optional("z", 0.0F),
            Vec3f::new
    );

    private static final YamlCodec<ArmorStandPose> POSE_CODEC = YamlCodec.record(
            VEC3F_CODEC.optional("head", Vec3f.ZERO),
            VEC3F_CODEC.optional("body", Vec3f.ZERO),
            VEC3F_CODEC.optional("left-arm", Vec3f.ZERO),
            VEC3F_CODEC.optional("right-arm", Vec3f.ZERO),
            VEC3F_CODEC.optional("left-leg", Vec3f.ZERO),
            VEC3F_CODEC.optional("right-leg", Vec3f.ZERO),
            ArmorStandPose::new
    );

    private static final YamlCodec<ArmorStandPoses> POSES_CODEC = YamlCodec.record(
            POSE_CODEC.optional("standing", ArmorStandPose.STANDING),
            POSE_CODEC.optional("sitting", ArmorStandPose.SITTING),
            POSE_CODEC.optional("crouching", ArmorStandPose.CROUCHING),
            POSE_CODEC.optional("sleeping", ArmorStandPose.SLEEPING),
            ArmorStandPoses::new
    );

    private static final YamlCodec<EquipFilterConfig> EQUIP_FILTER_CODEC = YamlCodec.record(
            YamlCodec.enumOf(PetsCoreConfig.FilterMode.class).optional("filter-mode", PetsCoreConfig.FilterMode.BLACK_LIST),
            YamlCodec.STRING_LIST.optional("materials", List.of()),
            YamlCodec.BOOL.optional("block-named-items", false),
            YamlCodec.BOOL.optional("block-enchanted-items", false),
            YamlCodec.BOOL.optional("block-custom-items", false),
            YamlCodec.STRING.optional("unequip-material", "SHEARS"),
            YamlCodec.BOOL.optional("allow-custom-hats", true),
            EquipFilterConfig::new
    );

    private static final YamlCodec<String> SOUND_CODEC = (node, diag) -> {
        String raw = YamlCodec.STRING.decode(node, diag);
        if (raw == null || raw.isBlank()) return raw;
        try {
            parseCompactSound(raw);
        } catch (IllegalArgumentException ex) {
            diag.error(node.span(), node.path(), ex.getMessage());
            return null;
        }
        return raw;
    };

    private static final YamlCodec<String> BACKGROUND_COLOR_CODEC = (node, diag) -> {
        String raw = YamlCodec.NON_BLANK_STRING.decode(node, diag);
        if (raw == null) return null;
        if (!"default".equalsIgnoreCase(raw.trim())) {
            try {
                parseBackgroundArgb(raw);
            } catch (IllegalArgumentException ex) {
                diag.error(node.span(), node.path(), ex.getMessage());
                return null;
            }
        }
        return raw;
    };

    /** Parses background color syntax ({@code transparent}, {@code #RRGGBB}, {@code #AARRGGBB}). */
    public static int parseBackgroundArgb(String raw) {
        String text = raw.trim();
        if ("transparent".equalsIgnoreCase(text)) return 0;
        if (text.startsWith("#")) text = text.substring(1);
        if (text.length() == 6) return 0xFF000000 | Integer.parseUnsignedInt(text, 16);
        if (text.length() == 8) return (int) Long.parseUnsignedLong(text, 16);
        throw new IllegalArgumentException("Invalid nametag background color: '" + raw + "'");
    }

    /** Parses Adventure sound keys without throwing. */
    public static @Nullable Key parseSoundKey(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        int colon = norm.indexOf(':');
        String ns = colon > 0 ? norm.substring(0, colon) : "minecraft";
        String val = colon > 0 ? norm.substring(colon + 1) : norm;
        return (Key.parseableNamespace(ns) && Key.parseableValue(val)) ? Key.key(ns, val) : null;
    }

    /** Parses {@code "key;volume;pitch"} feedback specs into an Adventure {@link Sound}. */
    public static Sound parseCompactSound(String spec) {
        if (spec.isBlank()) throw new IllegalArgumentException("Sound spec must not be blank");
        String[] parts = spec.split(";");
        if (parts.length > 3) throw new IllegalArgumentException("Invalid sound spec '" + spec + "'");
        Key key = parseSoundKey(parts[0]);
        if (key == null) throw new IllegalArgumentException("Invalid sound key in '" + spec + "'");
        float vol = parts.length >= 2 ? parseStrictFloat(parts[1]) : 0.75F;
        float pitch = parts.length >= 3 ? parseStrictFloat(parts[2]) : 1.0F;
        if (vol <= 0.0F) throw new IllegalArgumentException("Sound volume must be > 0 in '" + spec + "'");
        if (pitch < 0.1F || pitch > 2.0F) {
            throw new IllegalArgumentException("Sound pitch must be in [0.1, 2.0] in '" + spec + "'");
        }
        return Sound.sound(key, Sound.Source.NEUTRAL, vol, pitch);
    }

    private static float parseStrictFloat(String raw) {
        float value = Float.parseFloat(raw.trim());
        if (!Float.isFinite(value)) throw new IllegalArgumentException("Expected finite float: '" + raw + "'");
        return value;
    }

    private static final YamlCodec<InteractionConfig> INTERACTION_CODEC = YamlCodec.mapping(
            "Expected YAML mapping for interaction", r -> {
                HitboxConfig hitbox = new HitboxConfig(
                        r.opt("hitbox-mode", YamlCodec.enumOf(HitboxMode.class), HitboxMode.INTERACTION_ENTITY),
                        r.opt("default-hitbox-width", YamlCodec.floatRange(0.1F, 8.0F), 0.8F),
                        r.opt("default-hitbox-height", YamlCodec.floatRange(0.1F, 8.0F), 0.9F)
                );
                long debounce = r.opt("debounce-ms", YamlCodec.longRange(0L, 5_000L), 150L);
                boolean sneakMenu = r.opt("sneak-right-click-menu", YamlCodec.BOOL, true);
                EquipConfig equip = new EquipConfig(
                        r.opt("equip-enabled", YamlCodec.BOOL, true),
                        r.opt("equip-mode", YamlCodec.enumOf(EquipMode.class), EquipMode.COSMETIC),
                        r.opt("equip-require-sneak", YamlCodec.BOOL, true)
                );
                EquipFilterConfig filter = r.opt("equip-filter", EQUIP_FILTER_CODEC, EquipFilterConfig.DEFAULT);
                String eqSound = r.opt("equip-sound", SOUND_CODEC, "item.armor.equip_generic;0.75;1.15");
                String unEqSound = r.opt("unequip-sound", SOUND_CODEC, "entity.sheep.shear;0.7;1.2");
                r.warnUnknownKeys();
                return r.hasErrors() ? null : new InteractionConfig(hitbox, debounce, sneakMenu, equip, filter, eqSound, unEqSound);
            }
    );

    private static final YamlCodec<NametagConfig> NAMETAG_CODEC = YamlCodec.mapping(
            "Expected YAML mapping for nametag", r -> {
                String fmt = r.opt("format", YamlCodec.STRING, NametagConfig.DEFAULT.format());
                boolean applyNoNick = r.opt("apply-format-without-nickname", YamlCodec.BOOL, true);
                Display.Billboard billboard = r.opt("billboard", YamlCodec.enumOf(Display.Billboard.class), Display.Billboard.VERTICAL);
                int lineWidth = r.opt("line-width", YamlCodec.intRange(10, 2_000), 200);
                NametagVisual vis = new NametagVisual(
                        r.opt("background-color", BACKGROUND_COLOR_CODEC, "transparent"),
                        r.opt("text-opacity", YamlCodec.intRange(-128, 127), -1),
                        r.opt("shadow", YamlCodec.BOOL, true),
                        r.opt("see-through", YamlCodec.BOOL, false)
                );
                NametagScale scale = new NametagScale(
                        r.opt("min-scale", YamlCodec.floatRange(0.1F, 8.0F), 0.5F),
                        r.opt("scale-bonus", YamlCodec.floatRange(-4.0F, 8.0F), 0.25F)
                );
                NametagOffsets offsets = new NametagOffsets(
                        r.opt("y-offset", YamlCodec.floatRange(-4.0F, 8.0F), 0.25F),
                        r.opt("marker-y-offset", YamlCodec.floatRange(-4.0F, 8.0F), 0.65F)
                );
                r.warnUnknownKeys();
                return r.hasErrors() ? null : new NametagConfig(fmt, applyNoNick, billboard, lineWidth, vis, scale, offsets);
            }
    );

    private static final YamlCodec<VisualConfig> VISUAL_CODEC = YamlCodec.record(
            YamlCodec.enumOf(ItemDisplay.ItemDisplayTransform.class)
                    .optional("item-display-transform", ItemDisplay.ItemDisplayTransform.FIXED),
            YamlCodec.intRange(0, 40).optional("display-interpolation-duration", 2),
            YamlCodec.floatRange(0.0F, 5.0F).optional("particle-speed", 0.02F),
            POSES_CODEC.optional("armor-stand-poses", ArmorStandPoses.DEFAULT),
            VisualConfig::new
    );

    static PetsVisualConfig decodeSections(YamlFieldReader root) {
        return new PetsVisualConfig(
                root.opt("interaction", INTERACTION_CODEC, InteractionConfig.DEFAULT),
                root.opt("nametag", NAMETAG_CODEC, NametagConfig.DEFAULT),
                root.opt("visual", VISUAL_CODEC, VisualConfig.DEFAULT)
        );
    }
}
