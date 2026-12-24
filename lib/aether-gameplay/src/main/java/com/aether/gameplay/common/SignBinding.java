package com.aether.gameplay.common;

import com.aether.engine.runtime.AetherScheduler;
import com.aether.core.spatial.PackedPos;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.persistence.PersistentDataType;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/** Marks a matching sign after its change event has committed and binds its PDC to its world and position. */
public final class SignBinding {
    private final AetherScheduler scheduler;

    public SignBinding(AetherScheduler scheduler) {
        this.scheduler = scheduler;
    }

    public void bind(Block block, Side side, List<Component> expected, NamespacedKey key, UUID id) {
        bind(block, side, expected, key, id, () -> {});
    }

    public void bind(Block block, Side side, List<Component> expected, NamespacedKey key, UUID id, Runnable onBound) {
        var type = block.getType();
        var plainExpected = expected.stream().map(PlainTextComponentSerializer.plainText()::serialize).toList();
        scheduler.runAtChunkDelayed(block.getWorld(), block.getX() >> 4, block.getZ() >> 4, 1, () -> {
            if (block.getType() != type || !(block.getState() instanceof Sign sign) || sign.isWaxed()) return;
            var actual = sign.getSide(side).lines().stream().map(PlainTextComponentSerializer.plainText()::serialize).toList();
            if (!actual.equals(plainExpected)) return;
            sign.setWaxed(true);
            sign.getPersistentDataContainer().set(key, PersistentDataType.STRING, position(block) + id);
            sign.update(false, false);
            onBound.run();
        });
    }

    public @Nullable UUID read(Block block, NamespacedKey key) {
        if (!(block.getState(false) instanceof Sign sign) || !sign.isWaxed()) return null;
        String value = sign.getPersistentDataContainer().get(key, PersistentDataType.STRING);
        if (value == null) return null;
        String prefix = position(block);
        if (!value.startsWith(prefix)) return null;
        try {
            return UUID.fromString(value.substring(prefix.length()));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String position(Block block) {
        return block.getWorld().getUID() + "/" + PackedPos.packBlock(block.getX(), block.getY(), block.getZ()) + "/";
    }
}
