package com.aether.engine.protocol;

import com.aether.engine.internal.HudOutput;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;

import java.util.concurrent.RejectedExecutionException;

/** Leaves translatable components intact for Paper's per-channel packet encoder. */
@FunctionalInterface
interface HudPacketWriter extends HudOutput {
    boolean offer(Packet<? super ClientGamePacketListener> packet);

    /** Returning normally commits a diff only after the transport accepted its packet. */
    default void send(Packet<? super ClientGamePacketListener> packet) {
        if (!offer(packet)) throw new RejectedExecutionException("HUD packet refused by PLAY connection");
    }

    @Override default void actionBar(Component message) {
        send(new ClientboundSetActionBarTextPacket(PaperAdventure.asVanilla(message)));
    }

    @Override default Bar show(BossBar model) {
        return new VisibleBossBar(this, model);
    }
}
