package com.aether.engine.protocol;

import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;

/**
 * Lock-free {@link ClassValue}-cached integer classifier for the 21 game packets observed or
 * transformed by {@link ProtocolDuplexHandler}.
 */
final class PacketTags {

    static final int NONE = 0;
    static final int IN_MOVE = 1;
    static final int IN_VEHICLE = 2;
    static final int IN_INPUT = 3;
    static final int IN_CLICK = 4;
    static final int IN_INTERACT = 5;
    static final int IN_ATTACK = 6;
    static final int IN_ACCEPT_TELEPORT = 7;
    static final int IN_PLAYER_ACTION = 8;
    static final int IN_USE_ITEM_ON = 9;
    static final int OUT_BUNDLE = 10;
    static final int OUT_SET_PASSENGERS = 11;
    static final int OUT_ADD_ENTITY = 12;
    static final int OUT_CHUNK = 13;
    static final int OUT_FORGET_CHUNK = 14;
    static final int OUT_TELEPORT = 15;
    static final int OUT_RESPAWN = 16;
    static final int OUT_LOGIN = 17;
    static final int OUT_CONFIG = 18;
    static final int OUT_ATTRS = 19;
    static final int OUT_BLOCK_UPDATE = 20;
    static final int OUT_SECTION_BLOCKS_UPDATE = 21;

    private static final ClassValue<Integer> TAGS = new ClassValue<>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            return classify(type);
        }
    };

    private PacketTags() {}

    static int tagOf(Class<?> packetType) {
        return TAGS.get(packetType);
    }

    static boolean hasInbound(Class<?> packetType) {
        int tag = TAGS.get(packetType);
        return tag > NONE && tag < OUT_BUNDLE;
    }

    static boolean hasOutbound(Class<?> packetType) {
        return TAGS.get(packetType) >= OUT_BUNDLE;
    }

    private static int classify(Class<?> t) {
        int in = classifyInbound(t);
        return in != NONE ? in : classifyOutbound(t);
    }

    private static int classifyInbound(Class<?> t) {
        if (ServerboundMovePlayerPacket.class.isAssignableFrom(t)) return IN_MOVE;
        if (ServerboundMoveVehiclePacket.class.isAssignableFrom(t)) return IN_VEHICLE;
        if (ServerboundPlayerInputPacket.class.isAssignableFrom(t)) return IN_INPUT;
        if (ServerboundContainerClickPacket.class.isAssignableFrom(t)) return IN_CLICK;
        if (ServerboundInteractPacket.class.isAssignableFrom(t)) return IN_INTERACT;
        if (ServerboundAttackPacket.class.isAssignableFrom(t)) return IN_ATTACK;
        if (ServerboundAcceptTeleportationPacket.class.isAssignableFrom(t)) return IN_ACCEPT_TELEPORT;
        if (ServerboundPlayerActionPacket.class.isAssignableFrom(t)) return IN_PLAYER_ACTION;
        if (ServerboundUseItemOnPacket.class.isAssignableFrom(t)) return IN_USE_ITEM_ON;
        return NONE;
    }

    private static int classifyOutbound(Class<?> t) {
        int world = classifyOutboundWorld(t);
        return world != NONE ? world : classifyOutboundEntityAndSession(t);
    }

    private static int classifyOutboundWorld(Class<?> t) {
        if (ClientboundBundlePacket.class.isAssignableFrom(t)) return OUT_BUNDLE;
        if (ClientboundLevelChunkWithLightPacket.class.isAssignableFrom(t)) return OUT_CHUNK;
        if (ClientboundForgetLevelChunkPacket.class.isAssignableFrom(t)) return OUT_FORGET_CHUNK;
        if (ClientboundBlockUpdatePacket.class.isAssignableFrom(t)) return OUT_BLOCK_UPDATE;
        if (ClientboundSectionBlocksUpdatePacket.class.isAssignableFrom(t)) return OUT_SECTION_BLOCKS_UPDATE;
        return NONE;
    }

    private static int classifyOutboundEntityAndSession(Class<?> t) {
        if (ClientboundSetPassengersPacket.class.isAssignableFrom(t)) return OUT_SET_PASSENGERS;
        if (ClientboundAddEntityPacket.class.isAssignableFrom(t)) return OUT_ADD_ENTITY;
        if (ClientboundPlayerPositionPacket.class.isAssignableFrom(t)) return OUT_TELEPORT;
        if (ClientboundRespawnPacket.class.isAssignableFrom(t)) return OUT_RESPAWN;
        if (ClientboundLoginPacket.class.isAssignableFrom(t)) return OUT_LOGIN;
        if (ClientboundStartConfigurationPacket.class.isAssignableFrom(t)) return OUT_CONFIG;
        if (ClientboundUpdateAttributesPacket.class.isAssignableFrom(t)) return OUT_ATTRS;
        return NONE;
    }
}
