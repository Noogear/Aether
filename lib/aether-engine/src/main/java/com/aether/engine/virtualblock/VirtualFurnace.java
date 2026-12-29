package com.aether.engine.virtualblock;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.internal.EngineInternals;
import net.kyori.adventure.text.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Virtual smelting furnace state supporting {@link VirtualFurnaceKind#FURNACE},
 * {@link VirtualFurnaceKind#BLAST_FURNACE}, and {@link VirtualFurnaceKind#SMOKER} without world
 * block mutations or background tick schedulers. Steps inline on the player's tick thread while
 * open and catches up in bounded event jumps when reopened or broken.
 */
@ThreadSafe
public final class VirtualFurnace {

    public static final int SLOT_INPUT = 0;
    public static final int SLOT_FUEL = 1;
    public static final int SLOT_RESULT = 2;
    public static final int SLOT_COUNT = 3;

    /** Result returned when freezing and draining a virtual furnace upon block break. */
    public record DrainResult(List<org.bukkit.inventory.ItemStack> items, int experience) {
        public DrainResult {
            items = List.copyOf(items);
            if (experience < 0) throw new IllegalArgumentException("experience must be >= 0: " + experience);
        }
    }

    final ReentrantLock lock = new ReentrantLock();
    final VirtualFurnaceKind kind;
    final BlockState furnaceState;
    final RecipeManager.CachedCheck<SingleRecipeInput, ? extends AbstractCookingRecipe> recipeCheck;
    final NonNullList<ItemStack> slots = NonNullList.withSize(SLOT_COUNT, ItemStack.EMPTY);
    int litTimeRemaining;
    int litTotalTime;
    int cookingTimer;
    int cookingTotalTime;
    float speedMultiplier = 1.0F;
    float storedExperience;
    long lastGameTime = -1L;
    long lastStepTicks;
    volatile boolean frozen;
    volatile boolean litFlag;
    private volatile @Nullable Runnable changeListener;
    private volatile @Nullable ServerPlayer activeViewer;

    private VirtualFurnace(VirtualFurnaceKind kind) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.cookingTotalTime = kind.defaultCookTicks();
        this.furnaceState = VirtualFurnaceEngine.defaultFurnaceBlockState(kind);
        this.recipeCheck = VirtualFurnaceEngine.createRecipeCheck(kind);
    }

    /** Creates an empty virtual furnace of the given {@code kind}. */
    public static VirtualFurnace create(VirtualFurnaceKind kind) {
        return new VirtualFurnace(kind);
    }

    public VirtualFurnaceKind kind() { return kind; }
    public int size() { return SLOT_COUNT; }
    public boolean isFrozen() { return frozen; }
    public boolean isLit() { return litFlag; }

    public void onChange(@Nullable Runnable listener) {
        this.changeListener = listener;
    }

    public boolean isEmpty() {
        lock.lock();
        try {
            return slots.get(0).isEmpty() && slots.get(1).isEmpty() && slots.get(2).isEmpty();
        } finally {
            lock.unlock();
        }
    }

    public org.bukkit.inventory.@Nullable ItemStack getItem(int slot) {
        checkSlot(slot);
        lock.lock();
        try {
            return EngineInternals.toBukkitCopyOrNull(slots.get(slot));
        } finally {
            lock.unlock();
        }
    }

    public void setItem(int slot, org.bukkit.inventory.@Nullable ItemStack item) {
        checkSlot(slot);
        ItemStack nms = EngineInternals.toNmsCopy(item);
        lock.lock();
        try {
            if (frozen) return;
            slots.set(slot, nms);
            if (slot == SLOT_INPUT) cookingTimer = 0;
        } finally {
            lock.unlock();
        }
        fireChanged();
    }

    public org.bukkit.inventory.@Nullable ItemStack[] snapshotSlots() {
        org.bukkit.inventory.@Nullable ItemStack[] copy = new org.bukkit.inventory.ItemStack[SLOT_COUNT];
        lock.lock();
        try {
            for (int i = 0; i < SLOT_COUNT; i++) {
                copy[i] = EngineInternals.toBukkitCopyOrNull(slots.get(i));
            }
        } finally {
            lock.unlock();
        }
        return copy;
    }

    /** Opens the native Minecraft furnace UI inline on {@code player}'s owning tick thread. */
    @TickThreadOnly
    public void openMenu(
            Player player, World world, int x, int y, int z,
            Component title, BooleanSupplier stageStillValid,
            Consumer<Boolean> onLitChanged, Runnable onClose
    ) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(stageStillValid, "stageStillValid");
        Objects.requireNonNull(onLitChanged, "onLitChanged");
        Objects.requireNonNull(onClose, "onClose");
        ServerPlayer nmsPlayer = ((CraftPlayer) player).getHandle();
        ServerLevel level = ((CraftWorld) world).getHandle();
        TickThread.ensureTickThread(nmsPlayer, "Cannot open VirtualFurnace off entity tick thread");
        VirtualFurnaceEngine.openFurnaceMenu(
                this, nmsPlayer, level, new BlockPos(x, y, z), title, stageStillValid, onLitChanged, onClose
        );
    }

    /** Runs bounded lazy smelting catch-up up to {@code world}'s current game time. */
    @TickThreadOnly
    public void catchUp(World world, int x, int y, int z, @Nullable Consumer<Boolean> onLitChanged) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        BlockPos pos = new BlockPos(x, y, z);
        TickThread.ensureTickThread(level, pos, "Cannot tick VirtualFurnace off region thread");
        catchUpOnServer(level, pos, onLitChanged);
    }

    /** Atomically freezes this furnace and closes any active viewer UI without draining. */
    public void invalidateAndFreeze() {
        ServerPlayer viewer;
        lock.lock();
        try {
            if (frozen) return;
            frozen = true;
            litFlag = false;
            viewer = activeViewer;
            activeViewer = null;
        } finally {
            lock.unlock();
        }
        if (viewer != null && !viewer.hasDisconnected()) {
            viewer.closeContainer();
        }
    }

    /**
     * Runs final lazy catch-up, atomically freezes and closes any open viewer, and returns all
     * remaining items alongside accumulated smelting experience.
     */
    @TickThreadOnly
    public DrainResult drainAndFreeze(World world, int x, int y, int z) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        BlockPos pos = new BlockPos(x, y, z);
        TickThread.ensureTickThread(level, pos, "Cannot drain VirtualFurnace off region thread");
        catchUpOnServer(level, pos, null);
        ServerPlayer viewer;
        List<org.bukkit.inventory.ItemStack> remaining = new ArrayList<>(SLOT_COUNT);
        int exp;
        lock.lock();
        try {
            frozen = true;
            litFlag = false;
            viewer = activeViewer;
            activeViewer = null;
            for (int i = 0; i < SLOT_COUNT; i++) {
                org.bukkit.inventory.ItemStack bukkit = EngineInternals.toBukkitCopyOrNull(slots.get(i));
                if (bukkit != null && !bukkit.isEmpty()) remaining.add(bukkit);
                slots.set(i, ItemStack.EMPTY);
            }
            exp = consumeIntegerExpLocked(true);
        } finally {
            lock.unlock();
        }
        if (viewer != null && !viewer.hasDisconnected()) {
            viewer.closeContainer();
        }
        return new DrainResult(remaining, exp);
    }

    /** Encodes slots and smelting timers into a compact binary payload sharing the container blob column. */
    public byte[] serializeAsBytes() {
        return VirtualFurnaceCodec.encode(this);
    }

    /** Restores slots and smelting timers from bytes produced by {@link #serializeAsBytes()}. */
    public void loadFromBytes(byte[] bytes) {
        VirtualFurnaceCodec.decode(this, Objects.requireNonNull(bytes, "bytes"));
    }

    void catchUpOnServer(ServerLevel level, BlockPos pos, @Nullable Consumer<Boolean> onLitChanged) {
        long now = level.getGameTime();
        boolean litBefore, litAfter, changed;
        lock.lock();
        try {
            if (frozen) return;
            litBefore = litTimeRemaining > 0;
            if (lastGameTime < 0L || now < lastGameTime) {
                lastGameTime = now;
                return;
            }
            long elapsed = now - lastGameTime;
            if (elapsed <= 0L) return;
            lastGameTime = now;
            if (litTimeRemaining <= 0 && cookingTimer == 0
                    && (slots.get(SLOT_INPUT).isEmpty() || slots.get(SLOT_FUEL).isEmpty())) {
                return;
            }
            var rules = VirtualFurnaceEngine.serverRules(
                    level, pos, furnaceState, new VirtualFurnaceContainer(this, pos), recipeCheck
            );
            changed = VirtualFurnaceEngine.advanceEventJump(this, elapsed, rules);
            litAfter = litTimeRemaining > 0;
            litFlag = litAfter;
        } finally {
            lock.unlock();
        }
        if (changed) fireChanged();
        if (litBefore != litAfter && onLitChanged != null) onLitChanged.accept(litAfter);
    }

    boolean advanceForTest(long elapsedTicks, VirtualFurnaceEngine.SmeltRules rules) {
        lock.lock();
        try {
            boolean changed = VirtualFurnaceEngine.advanceEventJump(this, elapsedTicks, rules);
            litFlag = litTimeRemaining > 0;
            return changed;
        } finally {
            lock.unlock();
        }
    }

    void attachViewer(ServerPlayer viewer) { this.activeViewer = viewer; }
    void detachViewer(ServerPlayer viewer) { if (this.activeViewer == viewer) this.activeViewer = null; }

    void fireChanged() {
        Runnable listener = this.changeListener;
        if (listener != null) listener.run();
    }

    int consumeIntegerExpLocked(boolean roundUpRemainder) {
        int whole = (int) Math.floor(storedExperience);
        float frac = storedExperience - whole;
        if (roundUpRemainder && frac >= 0.5F) whole++;
        storedExperience = roundUpRemainder ? 0.0F : frac;
        return whole;
    }

    private static void checkSlot(int slot) {
        if (slot < 0 || slot >= SLOT_COUNT) {
            throw new IndexOutOfBoundsException("VirtualFurnace slot out of bounds: " + slot);
        }
    }
}
