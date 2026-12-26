package com.aether.engine.internal;

import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;

/**
 * Engine-internal particle packet builder capability bound by {@code ParticleBudget} on
 * {@code SessionRegistry}, enabling sibling engine subsystems (e.g. {@code scene}) to reuse
 * {@code ParticleFx.ParticleSpec}'s cached {@code ParticleOptions} without exposing NMS types
 * in public APIs or introducing package cycles.
 */
public interface ParticleAccess {

    /** Builds a single burst packet reusing the cached NMS options of {@code particleSpec}. */
    ClientboundLevelParticlesPacket buildBurstPacket(
            double x, double y, double z,
            Object particleSpec,
            float spreadX, float spreadY, float spreadZ, float speed, int count
    );
}
