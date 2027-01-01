package com.aether.shop.addon.playershop;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.item.ContainerPolicy;
import com.aether.engine.item.InventoryOps;
import com.aether.engine.item.InventoryProvider;
import com.aether.engine.item.NativeContainers;
import com.aether.engine.scene.SceneBudgetPolicy;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneOptions;
import com.aether.engine.scene.SceneSpec;
import com.aether.gameplay.managedblock.ContainerControl;
import com.aether.gameplay.managedblock.ContainerInteraction;
import com.aether.gameplay.managedblock.ContainerMount;
import com.aether.gameplay.managedblock.ManagedBlockService;
import com.aether.shop.api.ShopItems;
import it.unimi.dsi.fastutil.longs.Long2ObjectArrayMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/** 箱位由受管方块服务独占，业务索引只保存逻辑店铺和控制对象的关系。 */
final class BoxIndex {
    private static final String GROUP = "shop:containers";
    private static final NamespacedKey STAMP = new NamespacedKey("aethershop", "transaction");
    private final PlayerShopPlugin plugin;
    private final ManagedBlockService guards;
    private final SceneEngine scenes;
    private final ResourceScope lifetime;
    private final Map<UUID, Binding> bindings = new ConcurrentHashMap<>();
    private final Map<ContainerControl, Binding> controls = new ConcurrentHashMap<>();

    private final class Binding implements ContainerControl.Expansion {
        private volatile Box box;
        private volatile @Nullable UUID stamp;
        private final Long2ObjectMap<ContainerMount> mounts = Long2ObjectMaps.synchronize(new Long2ObjectArrayMap<>(2));
        private final ResourceScope scope = new ResourceScope(error -> plugin.getSLF4JLogger().error("Shop label cleanup", error));
        private ResourceScope.@Nullable Registration label;
        private volatile boolean available;
        private volatile boolean mismatch;
        private volatile @Nullable Long joining;
        private final ContainerControl control = new ContainerControl(InventoryProvider.Vanilla.INSTANCE, ContainerPolicy.Flow.CLOSED,
                (ContainerInteraction.Custom) (player, block, container) -> plugin.inspect(player, box), this, this::mounted, this::isolate);

        Binding(BoxStore.Saved row) {
            box = row.box();
            stamp = row.stamp();
            joining = row.half();
            mismatch = joining != null;
            if ("STAGED_LIQUIDATION".equals(row.state())) control.suspend();
        }

        boolean trading() { return available && !mismatch && !box.terms().paused(); }

        void available(boolean enabled) {
            available = enabled;
            control.automation().update(trading() ? ContainerPolicy.Flow.INPUT : ContainerPolicy.Flow.CLOSED);
        }

        void isolate() {
            if (mismatch) return;
            mismatch = true;
            available(false);
            plugin.getSLF4JLogger().error("Verify container {} at {} before reconciliation", box.id(), box.address());
        }

        private void mounted(Block part) {
            long pos = position(part);
            var address = box.address();
            var face = InventoryOps.chestPartner(part);
            long partner = face == null ? pos : PackedPos.packBlock(part.getX() + face.getModX(), part.getY(), part.getZ() + face.getModZ());
            long expected = pos == address.main() ? address.other() : address.main();
            if (joining == null && (partner != expected || !address.type().equals(part.getType().name()))) {
                isolate();
                if (face != null && partner != expected && !mounts.containsKey(partner)) {
                    joining = partner;
                    attach(partner);
                }
            }
            verifyCheckpoint(part, pos);
            if (pos == address.main()) display(part.getWorld());
        }

        private void verifyCheckpoint(Block part, long pos) {
            String read = NativeContainers.checkpoint(part, control.automation(), STAMP, null);
            if (stamp != null && !stamp.toString().equals(read) && !Objects.equals(joining, pos)) {
                plugin.getSLF4JLogger().error("Shop {} at {} checkpoint {} differs from ledger {}", box.id(), pos, read, stamp);
                isolate();
            }
        }

        synchronized void display(World world) {
            if (scope.isClosed()) return;
            if (label != null) label.close();
            var a = box.address();
            var terms = box.terms();
            var text = plugin.prices(terms);
            var options = SceneOptions.DEFAULT.withBudgetGroup(GROUP).withOwner(box.owner())
                    .withViewRadius(plugin.config().hologramRadius());
            label = scope.register(scenes.spawn(world, a.x() + 0.5, a.y() + 1.35, a.z() + 0.5, 0f, 0f,
                    List.of(SceneSpec.TextNode.simple(text)), options));
        }

        synchronized CompletableFuture<Void> attach(long pos) {
            if (scope.isClosed()) throw new IllegalStateException("Shop closed");
            var mount = guards.manageContainer(GROUP, box.address().world(), pos, control);
            mounts.put(pos, mount);
            return mount.ready();
        }

        @Override public boolean permits(Player player, Block added) {
            return trading() && plugin.mayExpand(player, box, added);
        }

        @Override public void joined(Block added) {
            var current = box;
            long pos = position(added);
            available(false);
            joining = pos;
            try {
                var mount = attach(pos);
                if (stamp != null) NativeContainers.checkpoint(added, control.automation(), STAMP, stamp.toString());
                plugin.expand(current, pos, mount).whenComplete((next, failure) -> {
                    if (failure != null) {
                        isolate();
                        plugin.getSLF4JLogger().error("Expansion incomplete {}", current.id(), failure);
                    } else {
                        box = next;
                        joining = null;
                        available(true);
                    }
                });
            } catch (RuntimeException error) {
                isolate();
                throw error;
            }
        }

        synchronized CompletableFuture<Void> close() {
            available(false);
            scope.close();
            var parts = mounts.values().toArray(ContainerMount[]::new);
            var tasks = new CompletableFuture<?>[parts.length];
            for (int i = parts.length - 1; i >= 0; i--) tasks[i] = parts[i].release();
            return CompletableFuture.allOf(tasks).whenComplete((v, error) -> controls.remove(control, this));
        }
    }

    BoxIndex(PlayerShopPlugin plugin, ResourceScope scope) {
        this.plugin = plugin;
        lifetime = scope;
        guards = plugin.get(ManagedBlockService.class);
        scenes = plugin.get(SceneEngine.class);
        scenes.setBudgetPolicy(GROUP, new SceneBudgetPolicy(plugin.config().hologramBudget(), false));
        scope.onClose(() -> {
            bindings.values().forEach(Binding::close);
            bindings.clear();
            controls.clear();
            scenes.clearBudgetPolicy(GROUP);
        });
    }

    void applyDisplay(int budget) {
        scenes.setBudgetPolicy(GROUP, new SceneBudgetPolicy(budget, false));
        plugin.scheduler().runGlobal(() -> {
            for (var binding : bindings.values()) {
                var world = Bukkit.getWorld(binding.box.address().world());
                if (world != null) binding.display(world);
            }
        });
    }

    private static long position(Block b) { return PackedPos.packBlock(b.getX(), b.getY(), b.getZ()); }

    @Nullable Box at(Block block) {
        var control = guards.containerAt(block);
        var b = control == null ? null : controls.get(control);
        return b == null ? null : b.box;
    }

    void publish() { lifetime.own(guards.publishContainers(GROUP)); }

    @Nullable Box find(UUID id) {
        var binding = bindings.get(id);
        return binding == null ? null : binding.box;
    }

    boolean trading(Box box) {
        var b = bindings.get(box.id());
        return b != null && b.box.equals(box) && b.trading();
    }

    boolean accessible(Box box) {
        var binding = require(box);
        return binding.available && !binding.mismatch;
    }

    void suspend(Box box) { require(box).control.suspend(); }

    boolean isolated(Box box) { return require(box).mismatch; }

    void available(Box box, boolean enabled) {
        var b = bindings.get(box.id());
        if (b != null && b.box.equals(box)) b.available(enabled);
    }

    void change(Box previous, Box next, boolean enabled) {
        var binding = require(previous);
        binding.box = next;
        var a = next.address();
        plugin.scheduler().runGlobal(() -> {
            var world = Bukkit.getWorld(a.world());
            if (world != null) binding.display(world);
        });
        binding.available(enabled);
    }

    CompletableFuture<Void> remove(UUID id) {
        var old = bindings.remove(id);
        return old == null ? CompletableFuture.completedFuture(null) : old.close();
    }

    private Binding register(BoxStore.Saved row) {
        if (lifetime.isClosed()) throw new IllegalStateException("Shop service closed");
        var binding = new Binding(row);
        if (bindings.putIfAbsent(row.box().id(), binding) != null) throw new IllegalStateException("Duplicate shop");
        controls.put(binding.control, binding);
        return binding;
    }

    CompletableFuture<Void> bind(BoxStore.Saved row) {
        var binding = register(row);
        return attach(row, binding::attach).whenComplete((v, error) -> {
            if (error != null) binding.isolate();
        });
    }

    CompletableFuture<Boolean> create(Box box, BoxStore store, int playerCap, int regionCap) {
        var row = new BoxStore.Saved(box, "ACTIVE", null, null);
        var binding = register(row);
        return create(row, binding::attach, () -> {
            if (binding.mismatch || binding.scope.isClosed()) throw new IllegalStateException("Shop changed during creation");
            return store.create(box, playerCap, regionCap);
        }, () -> {
            bindings.remove(box.id(), binding);
            return binding.close();
        }).thenApply(created -> {
            if (created) binding.available(true);
            return created;
        });
    }

    static CompletableFuture<Boolean> create(BoxStore.Saved row, LongFunction<CompletableFuture<Void>> mount,
                                             Supplier<CompletableFuture<Void>> save, Supplier<CompletableFuture<Void>> discard) {
        return attach(row, mount).thenCompose(v -> save.get()).thenApply(v -> true).exceptionallyCompose(error ->
                discard.get().handle((v, cleanup) -> {
                    if (cleanup == null && error.getCause() instanceof ContainerMount.Occupied) return false;
                    if (cleanup != null) error.addSuppressed(cleanup);
                    throw new CompletionException(error);
                }));
    }

    private static CompletableFuture<Void> attach(BoxStore.Saved row, LongFunction<CompletableFuture<Void>> mount) {
        return CompletableFuture.completedFuture(row).thenCompose(saved -> {
            var tasks = new ArrayList<CompletableFuture<Void>>(2);
            for (long pos : saved.box().address().positions()) tasks.add(mount.apply(pos));
            if (saved.half() != null) tasks.add(mount.apply(saved.half()));
            return CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new));
        });
    }

    private Binding require(Box box) {
        var binding = bindings.get(box.id());
        if (binding == null || !binding.box.equals(box)) throw new IllegalStateException("Stale shop");
        return binding;
    }

    boolean manage(Box box, Player player, Block target) {
        var b = require(box);
        if (!box.terms().paused() || b.mismatch) throw new IllegalStateException("Pause the shop first");
        return NativeContainers.open(player, target, b.control.automation());
    }

    private static void stamp(Binding binding, Box box, World world, UUID token) {
        for (long pos : box.address().positions()) {
            var block = world.getBlockAt(PackedPos.blockX(pos), PackedPos.blockY(pos), PackedPos.blockZ(pos));
            NativeContainers.checkpoint(block, binding.control.automation(), STAMP, token.toString());
        }
        binding.stamp = token;
    }

    CompletableFuture<Boolean> reconcile(Box box, Block block, UUID actor, BoxStore store) {
        var binding = require(box);
        if (!binding.mismatch) throw new IllegalStateException("No mismatch");
        var a = box.address();
        var world = block.getWorld();
        if (!box.equals(at(block))) throw new IllegalStateException("Wrong container");
        var physical = NativeContainers.physical(block);
        var next = box.reconcile(Box.address(block, physical));
        if (!a.type().equals(next.address().type())) throw new IllegalStateException("Wrong container type");
        binding.control.inventory(physical);
        var token = UUID.randomUUID();
        stamp(binding, next, world, token);
        return store.repair(box, next, token, actor).thenCompose(v -> {
            binding.joining = null;
            binding.mismatch = false;
            change(box, next, true);
            var obsolete = new ArrayList<CompletableFuture<Void>>();
            for (long pos : binding.mounts.keySet().toLongArray()) {
                if (pos != next.address().main() && pos != next.address().other()) obsolete.add(binding.mounts.remove(pos).release());
            }
            return CompletableFuture.allOf(obsolete.toArray(CompletableFuture[]::new)).thenApply(done -> true);
        });
    }

    CompletableFuture<Boolean> modify(Box box, UUID operation, Function<Inventory, Boolean> mutation) {
        var started = new AtomicBoolean();
        return access(box, false, (world, inventory) -> {
            started.set(true);
            if (!mutation.apply(inventory)) return false;
            stamp(require(box), box, world, operation);
            return true;
        }).exceptionallyCompose(error -> {
            if (started.get()) return CompletableFuture.failedFuture(error);
            plugin.getSLF4JLogger().warn("Shop unavailable before inventory change {}", box.id(), error);
            return CompletableFuture.completedFuture(false);
        });
    }

    Inventory stock(Box box, World world) { return inventory(box, world, false); }

    private Inventory inventory(Box box, World world, boolean restored) {
        var binding = bindings.get(box.id());
        if (binding == null || !binding.box.equals(box)) throw new IllegalStateException("Stale binding");
        if (binding.mismatch && !restored) throw new IllegalStateException("Unverified inventory");
        var physical = box.resolve(world);
        // 仅模板回滚会重建实体，交易必须直接使用已接管的槽位。
        for (long pos : box.address().positions()) {
            var block = world.getBlockAt(PackedPos.blockX(pos), PackedPos.blockY(pos), PackedPos.blockZ(pos));
            if (!box.equals(at(block))) throw new IllegalStateException("Stale shop");
            if (restored) guards.restoreContainer(block, binding.control);
        }
        return binding.control.inventory(restored ? box.resolve(world) : physical);
    }

    <T> CompletableFuture<T> access(Box box, Function<Inventory, T> action) {
        return access(box, false, (world, inventory) -> action.apply(inventory));
    }

    CompletableFuture<Boolean> restore(Box box, List<Box.Slot> slots) {
        return access(box, true, (world, inventory) -> {
            if (!inventory.isEmpty()) throw new IllegalStateException("Rollback destination occupied");
            for (var slot : slots) {
                var bundle = ShopItems.decodeBundle(slot.payload());
                inventory.setItem(slot.index(), bundle.sample().asQuantity(bundle.quantity()));
            }
            var binding = require(box);
            if (binding.stamp != null) stamp(binding, box, world, binding.stamp);
            binding.mismatch = false;
            return true;
        });
    }

    private <T> CompletableFuture<T> access(Box box, boolean restored, BiFunction<World, Inventory, T> action) {
        var a = box.address();
        var scheduler = plugin.scheduler();
        return scheduler.supplyGlobal(() -> Objects.requireNonNull(Bukkit.getWorld(a.world()))).thenCompose(world -> {
            int cx = a.x() >> 4, cz = a.z() >> 4;
            int ox = PackedPos.blockX(a.other()), oz = PackedPos.blockZ(a.other());
            boolean same = cx == (ox >> 4) && cz == (oz >> 4);
            var loaded = world.getChunkAtAsync(cx, cz, false);
            var ready = same ? loaded : loaded.thenCombine(world.getChunkAtAsync(ox >> 4, oz >> 4, false), (left, right) -> left);
            return ready.thenCompose(v -> scheduler.supplyAtChunk(world, cx, cz, () -> {
                        if (!world.isChunkLoaded(cx, cz) || !world.isChunkLoaded(ox >> 4, oz >> 4)
                                || !scheduler.isOnBlockThread(world, ox, oz)) throw new IllegalStateException("Unowned inventory");
                        return action.apply(world, inventory(box, world, restored));
                    }));
        });
    }
}
