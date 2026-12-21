package com.aether.engine.scene;

import com.aether.engine.skin.ResolvedSkin;
import com.google.common.collect.ImmutableMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.sound.Sound;
import net.minecraft.core.Holder;
import net.minecraft.core.Rotations;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.item.SwingAnimationType;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import org.bukkit.inventory.EquipmentSlot;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Zero-reflection compile-time accessor bridge exposing {@code protected static final} Paper 26.3
 * {@code Entity}/{@code Avatar}/{@code Mannequin} metadata IDs, {@code ArmorStand} public limb IDs,
 * {@code ResolvableProfile} conversion, {@code Attributes.SCALE} packets, and {@link SceneAction} encoding.
 * Never instantiated.
 */
abstract class NativeEntityAccessors extends Mannequin {

    private static final UUID SKIN_PROFILE_UUID = new UUID(0L, 0L);

    static final int ID_ENTITY_FLAGS = DATA_SHARED_FLAGS_ID.id();
    static final int ID_POSE = DATA_POSE.id();
    static final int ID_LIVING_FLAGS = DATA_LIVING_ENTITY_FLAGS.id();
    static final int ID_AVATAR_MAIN_HAND = DATA_PLAYER_MAIN_HAND.id();
    static final int ID_AVATAR_SKIN_LAYERS = DATA_PLAYER_MODE_CUSTOMISATION.id();
    static final int ID_MANNEQUIN_PROFILE = DATA_PROFILE.id();
    static final int ID_MANNEQUIN_IMMOVABLE = DATA_PROFILE.id() + 1;
    static final int ID_MANNEQUIN_DESCRIPTION = DATA_PROFILE.id() + 2;

    static final int BIT_ON_FIRE = 1 << FLAG_ONFIRE;
    static final int BIT_INVISIBLE = 1 << FLAG_INVISIBLE;
    static final int BIT_GLOWING = 1 << FLAG_GLOWING;
    static final int BIT_FALL_FLYING = 1 << FLAG_FALL_FLYING;
    static final int BIT_LIVING_USING = LIVING_ENTITY_FLAG_IS_USING;
    static final int BIT_LIVING_OFF_HAND = LIVING_ENTITY_FLAG_OFF_HAND;
    static final int BIT_LIVING_SPIN_ATTACK = LIVING_ENTITY_FLAG_SPIN_ATTACK;

    static final int ID_ARMOR_STAND_FLAGS = ArmorStand.DATA_CLIENT_FLAGS.id();
    static final int ID_ARMOR_STAND_HEAD = ArmorStand.DATA_HEAD_POSE.id();
    static final int ID_ARMOR_STAND_BODY = ArmorStand.DATA_BODY_POSE.id();
    static final int ID_ARMOR_STAND_LEFT_ARM = ArmorStand.DATA_LEFT_ARM_POSE.id();
    static final int ID_ARMOR_STAND_RIGHT_ARM = ArmorStand.DATA_RIGHT_ARM_POSE.id();
    static final int ID_ARMOR_STAND_LEFT_LEG = ArmorStand.DATA_LEFT_LEG_POSE.id();
    static final int ID_ARMOR_STAND_RIGHT_LEG = ArmorStand.DATA_RIGHT_LEG_POSE.id();

    private static final Pose[] NMS_POSES = {
            Pose.STANDING, Pose.FALL_FLYING, Pose.SLEEPING, Pose.SWIMMING, Pose.SPIN_ATTACK,
            Pose.CROUCHING, Pose.LONG_JUMPING, Pose.DYING, Pose.CROAKING, Pose.USING_TONGUE,
            Pose.SITTING, Pose.ROARING, Pose.SNIFFING, Pose.EMERGING, Pose.DIGGING,
            Pose.SLIDING, Pose.SHOOTING, Pose.INHALING
    };

    private NativeEntityAccessors(Level level) {
        super(EntityTypes.MANNEQUIN, level);
        throw new UnsupportedOperationException("Static accessor bridge cannot be instantiated");
    }

    static Pose toNmsPose(org.bukkit.entity.Pose pose) {
        int ord = pose.ordinal();
        return (ord >= 0 && ord < NMS_POSES.length) ? NMS_POSES[ord] : Pose.STANDING;
    }

    static Rotations toNmsRotations(Vector3fc vec) {
        return new Rotations(vec.x(), vec.y(), vec.z());
    }

    static HumanoidArm toNmsArm(boolean leftHanded) {
        return leftHanded ? HumanoidArm.LEFT : HumanoidArm.RIGHT;
    }

    static ResolvableProfile toNmsProfile(@Nullable ResolvedSkin skin) {
        if (skin == null) return Mannequin.DEFAULT_PROFILE;
        Property prop = new Property(ResolvedSkin.TEXTURES_PROPERTY, skin.value(), skin.signature());
        PropertyMap props = new PropertyMap(ImmutableMultimap.of(ResolvedSkin.TEXTURES_PROPERTY, prop));
        return ResolvableProfile.createResolved(new GameProfile(SKIN_PROFILE_UUID, "", props));
    }

    static ClientboundUpdateAttributesPacket buildScalePacket(int entityId, double scale) {
        AttributeInstance instance = new AttributeInstance(Attributes.SCALE, ignored -> {});
        instance.setBaseValue(scale);
        return new ClientboundUpdateAttributesPacket(entityId, List.of(instance));
    }

    static Packet<? super ClientGamePacketListener> buildActionPacket(int entityId, SceneAction action) {
        return switch (action) {
            case SceneAction.Swing swing -> buildSwingPacket(entityId, swing);
            case SceneAction.Hurt hurt -> new ClientboundHurtAnimationPacket(entityId, hurt.yaw());
            case SceneAction.EntityEvent ev -> buildEntityEventPacket(entityId, ev.eventId());
            case SceneAction.Animate anim -> buildAnimatePacket(entityId, anim.kind());
            case SceneAction.Passengers pax -> buildPassengersPacket(entityId, pax.rawIds());
        };
    }

    private static ClientboundSwingAnimationPacket buildSwingPacket(int entityId, SceneAction.Swing swing) {
        InteractionHand hand = swing.hand() == EquipmentSlot.OFF_HAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        SwingAnimation anim = switch (swing.style()) {
            case DEFAULT -> SwingAnimation.DEFAULT;
            case WHACK -> new SwingAnimation(SwingAnimationType.WHACK, swing.durationTicks());
            case STAB -> new SwingAnimation(SwingAnimationType.STAB, swing.durationTicks());
            case NONE -> new SwingAnimation(SwingAnimationType.NONE, swing.durationTicks());
        };
        return new ClientboundSwingAnimationPacket(entityId, hand, anim);
    }

    private static ClientboundEntityEventPacket buildEntityEventPacket(int entityId, byte eventId) {
        ByteBuf raw = PooledByteBufAllocator.DEFAULT.buffer(8, 16);
        try {
            FriendlyByteBuf buf = new FriendlyByteBuf(raw);
            buf.writeInt(entityId);
            buf.writeByte(eventId);
            return ClientboundEntityEventPacket.STREAM_CODEC.decode(buf);
        } finally {
            raw.release();
        }
    }

    private static ClientboundAnimatePacket buildAnimatePacket(int entityId, SceneAction.AnimationKind kind) {
        int code = switch (kind) {
            case WAKE_UP -> ClientboundAnimatePacket.WAKE_UP;
            case CRITICAL_HIT -> ClientboundAnimatePacket.CRITICAL_HIT;
            case MAGIC_CRITICAL_HIT -> ClientboundAnimatePacket.MAGIC_CRITICAL_HIT;
        };
        ByteBuf raw = PooledByteBufAllocator.DEFAULT.buffer(8, 16);
        try {
            FriendlyByteBuf buf = new FriendlyByteBuf(raw);
            buf.writeVarInt(entityId);
            buf.writeByte(code);
            return ClientboundAnimatePacket.STREAM_CODEC.decode(buf);
        } finally {
            raw.release();
        }
    }

    static ClientboundSoundPacket buildSoundPacket(double x, double y, double z, Sound sound) {
        Objects.requireNonNull(sound, "sound");
        Holder<SoundEvent> holder = PaperAdventure.resolveSound(sound.name());
        SoundSource source = PaperAdventure.asVanilla(sound.source());
        long seed = sound.seed().isPresent() ? sound.seed().getAsLong() : ThreadLocalRandom.current().nextLong();
        return new ClientboundSoundPacket(holder, source, x, y, z, sound.volume(), sound.pitch(), seed);
    }

    static ClientboundSetPassengersPacket buildPassengersPacket(int entityId, int[] passengers) {
        ByteBuf raw = PooledByteBufAllocator.DEFAULT.buffer(8 + passengers.length * 4);
        try {
            FriendlyByteBuf buf = new FriendlyByteBuf(raw);
            buf.writeVarInt(entityId);
            buf.writeVarIntArray(passengers);
            return ClientboundSetPassengersPacket.STREAM_CODEC.decode(buf);
        } finally {
            raw.release();
        }
    }
}
