package com.aether.engine.protocol;

import com.aether.engine.internal.HudOutput;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.minecraft.network.protocol.game.ClientboundBossEventPacket;
import net.minecraft.world.BossEvent;

import java.util.UUID;

/** Paper reads the Adventure model when vanilla factories snapshot each outbound diff. */
final class VisibleBossBar extends BossEvent implements HudOutput.Bar {
    private final HudPacketWriter output;

    VisibleBossBar(HudPacketWriter output, BossBar model) {
        super(UUID.randomUUID(), PaperAdventure.asVanilla(model.name()),
                PaperAdventure.asVanilla(model.color()), PaperAdventure.asVanilla(model.overlay()));
        this.output = output;
        this.adventure = model;
        output.send(ClientboundBossEventPacket.createAddPacket(this));
    }

    @Override public void title(Component title) {
        adventure.name(title);
        output.send(ClientboundBossEventPacket.createUpdateNamePacket(this));
    }

    @Override public void progress(float progress) {
        adventure.progress(progress);
        output.send(ClientboundBossEventPacket.createUpdateProgressPacket(this));
    }

    @Override public void style(BossBar.Color color, BossBar.Overlay overlay) {
        adventure.color(color).overlay(overlay);
        output.send(ClientboundBossEventPacket.createUpdateStylePacket(this));
    }

    @Override public void remove() {
        output.send(ClientboundBossEventPacket.createRemovePacket(getId()));
    }
}
