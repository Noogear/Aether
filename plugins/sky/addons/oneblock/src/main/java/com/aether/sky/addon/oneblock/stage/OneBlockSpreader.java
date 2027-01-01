package com.aether.sky.addon.oneblock.stage;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.fx.SoundSpec;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.CustomBlockProvider;
import com.aether.engine.item.Materials;
import com.aether.engine.particle.ParticleFx;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreadConfig.SpreadRule;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;

/**
 * Same-chunk, same-region spreading effect executor for OneBlock anchors. Converts eligible
 * surrounding real blocks in-chunk when a spreading block appears (or on bone meal right-click)
 * and offloads particle trail fan-out via {@link ParticleFx}.
 */
@TickThreadOnly
public final class OneBlockSpreader {

    private static final int MAX_CANDIDATES = 9 * 9 * 5;

    /** Minimal world grid abstraction enabling deterministic headless unit testing. */
    public interface BlockGrid {
        public Material typeAt(int x, int y, int z);
        public void setType(int x, int y, int z, Material material);

        default void setEntry(int x, int y, int z, BlockEntry entry) {
            if (!entry.isCustom()) {
                setType(x, y, z, entry.vanillaMaterial());
            }
        }
    }

    private final @Nullable ParticleFx particleFx;
    private final @Nullable BlockRegistry blockRegistry;

    public OneBlockSpreader(@Nullable ParticleFx particleFx, @Nullable BlockRegistry blockRegistry) {
        this.particleFx = particleFx;
        this.blockRegistry = blockRegistry;
    }

    /**
     * Rolls {@code rule.chance()} (unless {@code guaranteed}) and spreads to eligible same-chunk
     * real blocks around {@code (anchorX, anchorY, anchorZ)}, playing particles and sound only when
     * at least one block actually converts.
     */
    public int trySpread(World world, int anchorX, int anchorY, int anchorZ, SpreadRule rule, boolean guaranteed) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        if (!guaranteed && rng.nextDouble() >= rule.chance()) {
            return 0;
        }
        int cap = rule.maxBlocks();
        int[] outX = new int[cap];
        int[] outY = new int[cap];
        int[] outZ = new int[cap];
        int converted = spreadOnGrid(
                worldGrid(world), world.getMinHeight(), world.getMaxHeight(),
                anchorX, anchorY, anchorZ, rule, rng, outX, outY, outZ
        );
        if (converted > 0) {
            playSpreadEffects(world, anchorX, anchorY, anchorZ, rule, outX, outY, outZ, converted);
        }
        return converted;
    }

    /** Handles bone-meal right-click on a spreading OneBlock anchor, consuming 1 item only on success. */
    public boolean handleBonemealUse(
            Player player, World world, int x, int y, int z, EquipmentSlot hand, SpreadRule rule
    ) {
        ItemStack held = hand == EquipmentSlot.HAND
                ? player.getInventory().getItemInMainHand()
                : player.getInventory().getItemInOffHand();
        if (held.getType() != Material.BONE_MEAL || held.isEmpty()) {
            return false;
        }
        int converted = trySpread(world, x, y, z, rule, true);
        if (converted > 0 && player.getGameMode() != GameMode.CREATIVE) {
            held.subtract(1);
        }
        return true;
    }

    /** Pure deterministic spreading kernel enforcing same-chunk bounds and bedrock anchor protection. */
    public int spreadOnGrid(
            BlockGrid grid, int minY, int maxY,
            int anchorX, int anchorY, int anchorZ,
            SpreadRule rule, RandomGenerator rng,
            int[] outX, int[] outY, int[] outZ
    ) {
        int[] candX = new int[MAX_CANDIDATES];
        int[] candY = new int[MAX_CANDIDATES];
        int[] candZ = new int[MAX_CANDIDATES];
        int found = collectCandidates(grid, minY, maxY, anchorX, anchorY, anchorZ, rule, candX, candY, candZ);
        if (found == 0) {
            return 0;
        }
        int limit = Math.min(Math.min(rule.maxBlocks(), outX.length), found);
        return convertSelected(grid, maxY, rule, rng, candX, candY, candZ, found, limit, outX, outY, outZ);
    }

    private int collectCandidates(
            BlockGrid grid, int minY, int maxY,
            int anchorX, int anchorY, int anchorZ,
            SpreadRule rule, int[] candX, int[] candY, int[] candZ
    ) {
        int r = rule.radius();
        int vr = rule.verticalRadius();
        int anchorChunkX = anchorX >> 4;
        int anchorChunkZ = anchorZ >> 4;
        int count = 0;

        for (int dy = -vr; dy <= vr; dy++) {
            int ty = anchorY + dy;
            if (ty < minY || ty >= maxY) continue;
            for (int dx = -r; dx <= r; dx++) {
                int tx = anchorX + dx;
                if ((tx >> 4) != anchorChunkX) continue;
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    int tz = anchorZ + dz;
                    if ((tz >> 4) != anchorChunkZ) continue;
                    if (!isEligibleTarget(grid, tx, ty, tz, maxY, rule)) continue;
                    candX[count] = tx;
                    candY[count] = ty;
                    candZ[count] = tz;
                    count++;
                }
            }
        }
        return count;
    }

    private static boolean isEligibleTarget(
            BlockGrid grid, int x, int y, int z, int maxY, SpreadRule rule
    ) {
        if (!rule.targets().contains(grid.typeAt(x, y, z))) {
            return false;
        }
        if (!rule.requireAirAbove()) {
            return true;
        }
        return y + 1 < maxY && Materials.isAir(grid.typeAt(x, y + 1, z));
    }

    private static int convertSelected(
            BlockGrid grid, int maxY, SpreadRule rule, RandomGenerator rng,
            int[] candX, int[] candY, int[] candZ, int found, int limit,
            int[] outX, int[] outY, int[] outZ
    ) {
        Material[] decor = rule.decorBlocks();
        boolean canDecor = decor.length > 0 && rule.decorChance() > 0.0D;
        for (int i = 0; i < limit; i++) {
            int pick = i + rng.nextInt(found - i);
            int tx = candX[pick];
            int ty = candY[pick];
            int tz = candZ[pick];
            candX[pick] = candX[i];
            candY[pick] = candY[i];
            candZ[pick] = candZ[i];

            grid.setEntry(tx, ty, tz, rule.result());
            if (canDecor && ty + 1 < maxY && rng.nextDouble() < rule.decorChance()
                    && Materials.isAir(grid.typeAt(tx, ty + 1, tz))) {
                grid.setType(tx, ty + 1, tz, decor[rng.nextInt(decor.length)]);
            }
            outX[i] = tx;
            outY[i] = ty;
            outZ[i] = tz;
        }
        return limit;
    }

    private void playSpreadEffects(
            World world, int anchorX, int anchorY, int anchorZ,
            SpreadRule rule, int[] outX, int[] outY, int[] outZ, int count
    ) {
        double sx = anchorX + 0.5D;
        double sy = anchorY + 1.06D;
        double sz = anchorZ + 0.5D;
        ParticleFx fx = this.particleFx;
        var burst = rule.particle();
        if (fx != null && burst != null) {
            UUID worldId = world.getUID();
            var spec = burst.resolvedSpec();
            int perBlock = burst.style().count();
            var batch = fx.batch(worldId, sx, sy, sz, spec)
                    .ring(sx, sy, sz, 0.72D, Math.max(6, perBlock * 2));
            for (int i = 0; i < count; i++) {
                double tx = outX[i] + 0.5D;
                double ty = outY[i] + 1.06D;
                double tz = outZ[i] + 0.5D;
                batch.line(sx, sy, sz, tx, ty, tz, perBlock)
                        .burst(tx, ty + 0.06D, tz, burst.style());
            }
            batch.sendAsync();
        }
        SoundSpec sound = rule.sound();
        if (sound != null) {
            world.playSound(sound.resolve(ThreadLocalRandom.current().nextLong()), sx, sy, sz);
        }
    }

    private BlockGrid worldGrid(World world) {
        BlockRegistry blocks = this.blockRegistry;
        return new BlockGrid() {
            @Override
            public Material typeAt(int x, int y, int z) {
                return world.getType(x, y, z);
            }

            @Override
            public void setType(int x, int y, int z, Material material) {
                world.setType(x, y, z, material);
            }

            @Override
            public void setEntry(int x, int y, int z, BlockEntry entry) {
                if (!entry.isCustom()) {
                    world.setType(x, y, z, entry.vanillaMaterial());
                    return;
                }
                if (blocks != null && entry.customBlockId() != null) {
                    blocks.place(
                            new Location(world, x, y, z),
                            entry.customBlockId(),
                            entry.customProperties(),
                            CustomBlockProvider.PlaceOptions.SILENT
                    );
                }
            }
        };
    }
}
