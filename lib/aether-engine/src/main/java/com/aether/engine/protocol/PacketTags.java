package com.aether.engine.protocol;

import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;

/**
 * JVM-intrinsic {@link ClassValue} O(1) packet classification tags for {@link IngressDuplexHandler}.
 * ~95% of Minecraft traffic resolves to {@code 0} ({@code *_PASS}) and exits in a single branch.
 */
final class PacketTags {

    static final int IN_PASS = 0, IN_INTERACT = 1, IN_ATTACK = 2, IN_MOVE = 3, IN_VEHICLE = 4, IN_CONTAINER_CLICK = 5,
            IN_PLAYER_INPUT = 6;
    static final int OUT_PASS = 0, OUT_BUNDLE = 1, OUT_CHUNK = 2, OUT_FORGET = 3,
            OUT_RESPAWN = 4, OUT_LOGIN = 5, OUT_POS = 6, OUT_CONFIG = 7,
            OUT_SET_PASSENGERS = 8, OUT_ADD_ENTITY = 9, OUT_ATTRIBUTES = 10;

    static final ClassValue<Integer> INBOUND = new ClassValue<>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            if (ServerboundMovePlayerPacket.class.isAssignableFrom(type)) return IN_MOVE;
            if (ServerboundInteractPacket.class.isAssignableFrom(type)) return IN_INTERACT;
            if (ServerboundAttackPacket.class.isAssignableFrom(type)) return IN_ATTACK;
            if (ServerboundMoveVehiclePacket.class.isAssignableFrom(type)) return IN_VEHICLE;
            if (ServerboundPlayerInputPacket.class.isAssignableFrom(type)) return IN_PLAYER_INPUT;
            if (ServerboundContainerClickPacket.class.isAssignableFrom(type)) return IN_CONTAINER_CLICK;
            return IN_PASS;
        }
    };

    static final ClassValue<Integer> OUTBOUND = new ClassValue<>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            if (ClientboundBundlePacket.class.isAssignableFrom(type)) return OUT_BUNDLE;
            if (ClientboundLevelChunkWithLightPacket.class.isAssignableFrom(type)) return OUT_CHUNK;
            if (ClientboundForgetLevelChunkPacket.class.isAssignableFrom(type)) return OUT_FORGET;
            if (ClientboundPlayerPositionPacket.class.isAssignableFrom(type)) return OUT_POS;
            if (ClientboundRespawnPacket.class.isAssignableFrom(type)) return OUT_RESPAWN;
            if (ClientboundLoginPacket.class.isAssignableFrom(type)) return OUT_LOGIN;
            if (ClientboundStartConfigurationPacket.class.isAssignableFrom(type)) return OUT_CONFIG;
            if (ClientboundSetPassengersPacket.class.isAssignableFrom(type)) return OUT_SET_PASSENGERS;
            if (ClientboundAddEntityPacket.class.isAssignableFrom(type)) return OUT_ADD_ENTITY;
            if (ClientboundUpdateAttributesPacket.class.isAssignableFrom(type)) return OUT_ATTRIBUTES;
            return OUT_PASS;
        }
    };

    private PacketTags() {}
}
