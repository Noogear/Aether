package com.aether.engine.virtualblock;

import com.aether.engine.internal.EngineInternals;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Compact binary codec for {@link VirtualFurnace} state (slot items plus smelting timers and
 * stored experience) sharing the existing container persistence blob column.
 */
final class VirtualFurnaceCodec {

    private static final int MAGIC = 0x41464E01;

    record StateSnapshot(
            int litTimeRemaining,
            int litTotalTime,
            int cookingTimer,
            int cookingTotalTime,
            float speedMultiplier,
            float storedExperience,
            long lastGameTime
    ) {}

    private VirtualFurnaceCodec() {}

    static byte[] encode(VirtualFurnace furnace) {
        org.bukkit.inventory.@Nullable ItemStack[] snap = new org.bukkit.inventory.ItemStack[VirtualFurnace.SLOT_COUNT];
        StateSnapshot state = captureSnapshot(furnace, snap);
        byte[] itemBytes = org.bukkit.inventory.ItemStack.serializeItemsAsBytes(snap);
        return encodeParts(state, itemBytes);
    }

    static void decode(VirtualFurnace furnace, byte[] bytes) {
        if (bytes.length == 0) return;
        if (bytes.length < 36 || readIntBE(bytes) != MAGIC) {
            throw new IllegalArgumentException("Invalid VirtualFurnace binary payload");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            StateSnapshot state = readHeader(in);
            int itemLen = in.readInt();
            byte[] itemBytes = in.readNBytes(itemLen);
            org.bukkit.inventory.ItemStack[] loaded =
                    org.bukkit.inventory.ItemStack.deserializeItemsFromBytes(itemBytes);
            applyLoadedState(furnace, loaded, state);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    static byte[] encodeParts(StateSnapshot state, byte[] itemBytes) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(40 + itemBytes.length);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(MAGIC);
            out.writeInt(state.litTimeRemaining());
            out.writeInt(state.litTotalTime());
            out.writeInt(state.cookingTimer());
            out.writeInt(state.cookingTotalTime());
            out.writeFloat(state.speedMultiplier());
            out.writeFloat(state.storedExperience());
            out.writeLong(state.lastGameTime());
            out.writeInt(itemBytes.length);
            out.write(itemBytes);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return baos.toByteArray();
    }

    static StateSnapshot decodeHeaderOnly(byte[] bytes) {
        if (bytes.length < 36 || readIntBE(bytes) != MAGIC) {
            throw new IllegalArgumentException("Invalid VirtualFurnace header");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            return readHeader(in);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    static StateSnapshot captureState(VirtualFurnace furnace) {
        furnace.lock.lock();
        try {
            return new StateSnapshot(
                    furnace.litTimeRemaining, furnace.litTotalTime,
                    furnace.cookingTimer, furnace.cookingTotalTime,
                    furnace.speedMultiplier, furnace.storedExperience, furnace.lastGameTime
            );
        } finally {
            furnace.lock.unlock();
        }
    }

    static void restoreStateOnly(VirtualFurnace furnace, StateSnapshot state) {
        furnace.lock.lock();
        try {
            if (furnace.frozen) return;
            furnace.litTimeRemaining = state.litTimeRemaining();
            furnace.litTotalTime = state.litTotalTime();
            furnace.cookingTimer = state.cookingTimer();
            furnace.cookingTotalTime = state.cookingTotalTime();
            furnace.speedMultiplier = state.speedMultiplier();
            furnace.storedExperience = state.storedExperience();
            furnace.lastGameTime = state.lastGameTime();
            furnace.litFlag = furnace.litTimeRemaining > 0;
        } finally {
            furnace.lock.unlock();
        }
    }

    private static StateSnapshot captureSnapshot(
            VirtualFurnace furnace, org.bukkit.inventory.@Nullable ItemStack[] outSlots
    ) {
        furnace.lock.lock();
        try {
            for (int i = 0; i < VirtualFurnace.SLOT_COUNT; i++) {
                outSlots[i] = EngineInternals.toBukkitCopyOrNull(furnace.slots.get(i));
            }
            return new StateSnapshot(
                    furnace.litTimeRemaining, furnace.litTotalTime,
                    furnace.cookingTimer, furnace.cookingTotalTime,
                    furnace.speedMultiplier, furnace.storedExperience, furnace.lastGameTime
            );
        } finally {
            furnace.lock.unlock();
        }
    }

    private static void applyLoadedState(
            VirtualFurnace furnace, org.bukkit.inventory.ItemStack[] loaded, StateSnapshot state
    ) {
        ItemStack[] nms = toNmsSlots(loaded);
        furnace.lock.lock();
        try {
            if (furnace.frozen) return;
            for (int i = 0; i < VirtualFurnace.SLOT_COUNT; i++) furnace.slots.set(i, nms[i]);
            furnace.litTimeRemaining = state.litTimeRemaining();
            furnace.litTotalTime = state.litTotalTime();
            furnace.cookingTimer = state.cookingTimer();
            furnace.cookingTotalTime = state.cookingTotalTime();
            furnace.speedMultiplier = state.speedMultiplier();
            furnace.storedExperience = state.storedExperience();
            furnace.lastGameTime = state.lastGameTime();
            furnace.litFlag = furnace.litTimeRemaining > 0;
        } finally {
            furnace.lock.unlock();
        }
    }

    private static ItemStack[] toNmsSlots(org.bukkit.inventory.ItemStack[] loaded) {
        ItemStack[] nms = new ItemStack[VirtualFurnace.SLOT_COUNT];
        for (int i = 0; i < VirtualFurnace.SLOT_COUNT; i++) {
            nms[i] = EngineInternals.toNmsCopy(i < loaded.length ? loaded[i] : null);
        }
        return nms;
    }

    private static StateSnapshot readHeader(DataInputStream in) throws IOException {
        in.readInt();
        int litRem = Math.max(0, in.readInt());
        int litTot = Math.max(0, in.readInt());
        int cook = Math.max(0, in.readInt());
        int cookTot = Math.max(1, in.readInt());
        float speed = in.readFloat();
        float exp = Math.max(0.0F, in.readFloat());
        long lastTick = in.readLong();
        return new StateSnapshot(litRem, litTot, cook, cookTot, speed > 0.0F ? speed : 1.0F, exp, lastTick);
    }

    private static int readIntBE(byte[] b) {
        return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
    }
}
