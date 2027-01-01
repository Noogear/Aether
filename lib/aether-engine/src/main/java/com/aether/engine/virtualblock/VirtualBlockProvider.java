package com.aether.engine.virtualblock;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Per-viewer virtual block provider backed by a real server-side anchor block (typically bedrock).
 * Mask lookups run inline on outbound packet threads and must remain non-blocking; break and use
 * callbacks run inline on the acting player's owning tick thread without extra scheduling hops.
 */
@ThreadSafe
public interface VirtualBlockProvider {

    /**
     * Optional mining physics profile for custom blocks whose hardness or tool rules differ from
     * the client-visual {@link BlockData}. Return {@code null} for vanilla blocks.
     */
    record MiningProfile(
            BlockData serverBlockData,
            float hardness,
            boolean requireCorrectTool,
            boolean correctTool,
            float incorrectToolSpeed
    ) {
        public MiningProfile {
            Objects.requireNonNull(serverBlockData, "serverBlockData");
        }
    }

    /** Context supplied when a player completes breaking a disguised virtual block. */
    record BreakContext(
            Player player,
            World world,
            int x,
            int y,
            int z,
            BlockData brokenMask,
            ItemStack tool,
            boolean creative
    ) {
        public BreakContext {
            Objects.requireNonNull(player, "player");
            Objects.requireNonNull(world, "world");
            Objects.requireNonNull(brokenMask, "brokenMask");
            Objects.requireNonNull(tool, "tool");
        }
    }

    /** Result controlling the replacement disguise, drops, experience, and feedback after a break. */
    record BreakOutcome(
            @Nullable BlockData nextMask,
            List<ItemStack> customDrops,
            boolean includeVanillaDrops,
            int customExp,
            boolean includeVanillaExp,
            boolean playBreakEffect,
            boolean privateDrops
    ) {
        public BreakOutcome {
            customDrops = List.copyOf(customDrops);
            if (customExp < 0) {
                throw new IllegalArgumentException("customExp must be >= 0: " + customExp);
            }
        }

        /** Standard break outcome using vanilla loot and experience for the broken disguise block. */
        public static BreakOutcome vanilla(@Nullable BlockData nextMask, boolean privateDrops) {
            return new BreakOutcome(nextMask, List.of(), true, 0, true, true, privateDrops);
        }

        /** Custom break outcome replacing vanilla loot and experience with explicit rewards. */
        public static BreakOutcome custom(
                @Nullable BlockData nextMask, List<ItemStack> customDrops, int customExp, boolean privateDrops
        ) {
            return new BreakOutcome(nextMask, customDrops, false, customExp, false, true, privateDrops);
        }
    }

    /** Context supplied when a player right-clicks a disguised virtual block. */
    record UseContext(
            Player player,
            World world,
            int x,
            int y,
            int z,
            BlockData currentMask,
            EquipmentSlot hand,
            BlockFace face,
            boolean sneaking
    ) {
        public UseContext {
            Objects.requireNonNull(player, "player");
            Objects.requireNonNull(world, "world");
            Objects.requireNonNull(currentMask, "currentMask");
            Objects.requireNonNull(hand, "hand");
            Objects.requireNonNull(face, "face");
        }
    }

    /** Disposition returned by {@link #onUse(UseContext)}. */
    enum UseOutcome {
        /** Interaction was handled by the provider; acknowledge and suppress vanilla block placement. */
        CONSUMED,
        /** Delegate directly to vanilla right-click handling on the current tick thread. */
        PASSTHROUGH
    }

    /**
     * Resolves the disguised {@link BlockData} displayed to {@code viewerId} at {@code (x, y, z)},
     * or {@code null} to expose the underlying real block. Called inline on Netty outbound threads;
     * must remain lock-free, non-blocking, and free of tick-bound Bukkit/world/placeholder calls.
     */
    @Nullable BlockData resolveMask(UUID worldId, int x, int y, int z, UUID viewerId, @Nullable Player viewer);

    /**
     * Resolves the authoritative disguised {@link BlockData} on the viewer's owning tick thread.
     * Providers with tick-bound conditions override this to evaluate safely on the tick thread and
     * publish a lock-free mask snapshot for {@link #resolveMask}.
     */
    @TickThreadOnly
    default @Nullable BlockData resolveAuthoritativeMask(World world, int x, int y, int z, Player viewer) {
        return resolveMask(world.getUID(), x, y, z, viewer.getUniqueId(), viewer);
    }

    /** Tests whether {@code player} may mine the virtual block at {@code (x, y, z)}. */
    default boolean canBreak(World world, int x, int y, int z, Player player) {
        return true;
    }

    /**
     * Optionally resolves custom mining hardness and tool parameters for custom blocks on the
     * player's owning tick thread. Returns {@code null} for vanilla blocks (native packet-free path).
     */
    default @Nullable MiningProfile resolveMiningProfile(
            World world, int x, int y, int z, Player player, ItemStack tool
    ) {
        return null;
    }

    /** Computes the next disguise and drop outcome after a validated break on the player tick thread. */
    BreakOutcome onBreak(BreakContext context);

    /** Handles a right-click interaction on the player tick thread. */
    default UseOutcome onUse(UseContext context) {
        return UseOutcome.PASSTHROUGH;
    }
}
