package com.aether.gameplay.managedblock;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.item.ContainerPolicy;
import com.aether.engine.item.InventoryProvider;
import com.aether.engine.item.NativeContainers;
import com.aether.engine.world.chunk.AetherChunk;
import com.aether.gameplay.managedblock.ManagedBlockBucket.ManagedEntry;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.persistence.PersistentDataType;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;

/** 区块 PDC 只记录各组受管坐标。业务索引发布前先封闭旧箱，绝不复制 Items。 */
final class ContainerBindings {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ContainerBindings.class);
    static final ContainerControl SEALED = new ContainerControl(InventoryProvider.Vanilla.INSTANCE,
            ContainerPolicy.Flow.CLOSED, ContainerInteraction.Standard.DENY, null);
    private static final NamespacedKey KEY = new NamespacedKey("aether", "managed_containers");
    private final ManagedBlockService service;
    private final ChunkDispatch dispatch;
    private final Set<String> published = ConcurrentHashMap.newKeySet();

    ContainerBindings(ManagedBlockService service, ChunkDispatch dispatch) {
        this.service = service;
        this.dispatch = dispatch;
    }

    private record Address(java.util.UUID world, long chunk) {}
    // 按区块发布不可变快照，加载时不在映射锁内执行区域回调。
    private final Map<Address, Long2ObjectOpenHashMap<Mount>> desired = new ConcurrentHashMap<>();

    final class Mount implements ContainerMount {
        final Address address;
        final String group;
        final long pos;
        final ContainerControl control;
        final CompletableFuture<Void> installed = new CompletableFuture<>();
        final CompletableFuture<Void> removed = new CompletableFuture<>();
        volatile @Nullable ManagedEntry current;
        private boolean closing;

        Mount(String group, java.util.UUID world, long pos, ContainerControl control) {
            this.group = group;
            this.pos = pos;
            this.control = control;
            address = new Address(world, PackedPos.packChunkFromBlock(PackedPos.blockX(pos), PackedPos.blockZ(pos)));
        }

        synchronized void register(World world) {
            if (closing || current != null) return;
            var entry = new ManagedEntry(group, world, control);
            entry.mount = this;
            service.protect(world, PackedPos.blockX(pos), PackedPos.blockY(pos), PackedPos.blockZ(pos), entry);
            current = entry;
        }

        @Override public CompletableFuture<Void> ready() { return installed.copy(); }

        @Override public synchronized CompletableFuture<Void> release() {
            if (closing) return removed.copy();
            closing = true;
            var entry = current;
            if (entry != null) {
                var world = Objects.requireNonNull(entry.world);
                var chunk = service.findChunk(address.world(), address.chunk());
                var bucket = bucket(world, pos);
                if (chunk != null && bucket != null && ContainerBindings.this.release(chunk, bucket, pos, entry)) return removed.copy();
            }
            complete();
            return removed.copy();
        }

        void complete() {
            desired.computeIfPresent(address, (k, entries) -> {
                if (entries.get(pos) != this) return entries;
                if (entries.size() == 1) return null;
                var next = entries.clone();
                next.remove(pos);
                return next;
            });
            installed.cancel(false);
            current = null;
            removed.complete(null);
        }
    }

    ContainerMount bind(String group, java.util.UUID id, @Nullable World world, long pos, ContainerControl control) {
        var name = Objects.requireNonNull(NamespacedKey.fromString(group), "Invalid container group");
        if (!name.toString().equals(group)) throw new IllegalArgumentException("Use a namespaced group");
        var mount = new Mount(group, id, pos, Objects.requireNonNull(control));
        desired.compute(mount.address, (k, map) -> {
            var entries = map == null ? new Long2ObjectOpenHashMap<Mount>(2) : map.clone();
            if (entries.putIfAbsent(pos, mount) != null) throw new ContainerMount.Occupied(pos);
            return entries;
        });
        try {
            if (world != null) mount.register(world);
            int x = PackedPos.blockX(pos), z = PackedPos.blockZ(pos);
            if (world == null || !world.isChunkLoaded(x >> 4, z >> 4)) mount.installed.complete(null);
            else dispatch.runAtBlock(world, x, z, () -> mountInitial(mount, world));
            return mount;
        } catch (RuntimeException error) {
            mount.close();
            throw error;
        }
    }

    private void mountInitial(Mount mount, World world) {
        try {
            var bucket = bucket(world, mount.pos);
            var entry = mount.current;
            if (entry != null && bucket != null && !mount.control.suspended() && bucket.containerAt(mount.pos) == entry
                    && world.isChunkLoaded(PackedPos.chunkX(mount.address.chunk()), PackedPos.chunkZ(mount.address.chunk()))) {
                var block = block(world, mount.pos);
                mount.control.attach(block);
                mark(block.getChunk(), mount.group, mount.pos, true);
            }
            mount.installed.complete(null);
        } catch (RuntimeException error) {

            mount.installed.completeExceptionally(error);
            LOG.error("Container attach failed {} at {}", mount.group, mount.pos, error);
        }
    }

    void unloaded(ManagedBlockBucket bucket) {
        bucket.forEachContainer(row -> {
            var entry = row.getValue();
            var mount = entry.mount;
            if (mount != null && mount.current == entry) mount.current = null;
        });
    }

    Registration publish(String group, Map<ManagedBlockBucket, AetherChunk> active) {
        if (!published.add(group)) throw new IllegalStateException("Already published " + group);
        active.forEach((bucket, chunk) -> bucket.forEachContainer(row -> {
            var entry = row.getValue();
            if (entry.control == SEALED && group.equals(entry.ownerId)) {
                release(chunk, bucket, row.getLongKey(), entry);
            }
        }));
        return () -> {
            if (!published.remove(group)) return;
            active.keySet().forEach(bucket -> bucket.forEachContainer(row -> {
                var entry = row.getValue();
                if (entry.control != null && entry.control != SEALED && group.equals(entry.ownerId)) {
                    seal(bucket, row.getLongKey(), entry);
                }
            }));
        };
    }

    private void seal(ManagedBlockBucket bucket, long pos, ManagedEntry entry) {
        var reservation = bucket.seal(pos, entry);
        if (reservation == null) return;
        entry.control.automation().update(ContainerPolicy.Flow.CLOSED);
        if (entry.mount != null) entry.mount.complete();
        // 整服停机时 Folia 已停止区域线程。保留原生实体和 PDC，只有在线卸载才切换到封闭实体。
        if (dispatch.stopping() || entry.control.suspended()) return;
        var world = Objects.requireNonNull(entry.world);
        int x = PackedPos.blockX(pos), z = PackedPos.blockZ(pos);
        if (!world.isChunkLoaded(x >> 4, z >> 4)) return;
        dispatch.runAtBlock(world, x, z, () -> {
            if (bucket.containerAt(pos) == reservation && world.isChunkLoaded(x >> 4, z >> 4)) {
                SEALED.attach(block(world, pos));
            }
        });
    }

    int removeByOwner(String group, AetherChunk chunk, ManagedBlockBucket bucket) {
        var snapshot = bucket.containerSnapshot();
        if (snapshot == null) return 0;
        int removed = 0;
        for (var row : snapshot.long2ObjectEntrySet()) {
            var entry = row.getValue();
            if (entry.control != null && group.equals(entry.ownerId) && release(chunk, bucket, row.getLongKey(), entry)) {
                removed++;
            }
        }
        return removed;
    }

    boolean release(AetherChunk chunk, ManagedBlockBucket bucket, long pos, ManagedEntry entry) {
        if (bucket.containerAt(pos) != entry) return false;
        var world = Objects.requireNonNull(entry.world);
        var mount = entry.mount;
        boolean restore = published.contains(entry.ownerId) && !dispatch.stopping();
        Runnable finish = () -> {
            try {
                if (restore && bucket.containerAt(pos) == entry && published.contains(entry.ownerId)
                        && world.isChunkLoaded(chunk.chunkX(), chunk.chunkZ())) {
                    var block = block(world, pos);
                    NativeContainers.release(block, entry.control.automation());
                    mark(block.getChunk(), entry.ownerId, pos, false);
                }
                service.forget(chunk, bucket, pos, entry);
                if (mount != null) mount.complete();
            } catch (RuntimeException failure) {
                if (mount != null) mount.removed.completeExceptionally(failure);
                LOG.error("Failed to release {} at {}", entry.ownerId, pos, failure);
            }
        };
        if (restore && world.isChunkLoaded(chunk.chunkX(), chunk.chunkZ())) {
            dispatch.runAtBlock(world, PackedPos.blockX(pos), PackedPos.blockZ(pos), finish);
        } else finish.run();
        return true;
    }

    @Nullable ContainerControl at(Block block) {
        long pos = PackedPos.packBlock(block.getX(), block.getY(), block.getZ());
        var bucket = bucket(block.getWorld(), pos);
        var entry = bucket == null ? null : bucket.containerAt(pos);
        return entry == null ? null : entry.control;
    }

    void load(Chunk chunk) {
        var world = chunk.getWorld();
        var wanted = desired.get(new Address(world.getUID(), PackedPos.packChunk(chunk.getX(), chunk.getZ())));
        if (wanted != null) wanted.values().forEach(mount -> mount.register(world));
        var marked = reserveMarked(chunk);
        var bucket = service.bucket(world.getUID(), PackedPos.packChunk(chunk.getX(), chunk.getZ()));
        if (bucket == null) return;
        bucket.forEachContainer(row -> {
            var entry = row.getValue();
            if (entry.control == null || entry.control.suspended()) return;
            long pos = row.getLongKey();
            try {
                entry.control.attach(block(world, pos));
                if (marked == null || !marked.contains(pos)) mark(chunk, entry.ownerId, pos, true);
            } catch (RuntimeException failure) {

                LOG.error("Cannot attach managed container {} in {} at {}", entry.ownerId, world.getUID(), pos, failure);
            }
        });
    }

    private it.unimi.dsi.fastutil.longs.@Nullable LongOpenHashSet reserveMarked(Chunk chunk) {
        var data = chunk.getPersistentDataContainer().get(KEY, PersistentDataType.TAG_CONTAINER);
        if (data == null) return null;
        var marked = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (var key : data.getKeys()) {
            var positions = data.get(key, PersistentDataType.LONG_ARRAY);
            if (positions == null) continue;
            var group = key.toString();
            for (long pos : positions) {
                marked.add(pos);
                reserve(chunk, group, pos);
            }
        }
        return marked;
    }

    private void reserve(Chunk chunk, String group, long pos) {
        int x = PackedPos.blockX(pos), z = PackedPos.blockZ(pos);
        if (x >> 4 != chunk.getX() || z >> 4 != chunk.getZ()) return;
        var world = chunk.getWorld();
        var bucket = bucket(world, pos);
        if (bucket != null && bucket.container(pos)) return;
        if (published.contains(group)) {
            mark(chunk, group, pos, false);
            return;
        }
        var lease = service.protect(world, x, PackedPos.blockY(pos), z, new ManagedEntry(group, world, SEALED));
        if (published.contains(group)) lease.close();
    }

    private @Nullable ManagedBlockBucket bucket(World world, long pos) {
        return service.bucket(world.getUID(), PackedPos.packChunkFromBlock(PackedPos.blockX(pos), PackedPos.blockZ(pos)));
    }

    private static Block block(World world, long pos) {
        return world.getBlockAt(PackedPos.blockX(pos), PackedPos.blockY(pos), PackedPos.blockZ(pos));
    }

    private static void mark(Chunk chunk, String group, long pos, boolean add) {
        var data = chunk.getPersistentDataContainer();
        var groups = data.get(KEY, PersistentDataType.TAG_CONTAINER);
        if (groups == null) groups = data.getAdapterContext().newPersistentDataContainer();
        var name = Objects.requireNonNull(NamespacedKey.fromString(group));
        var saved = groups.get(name, PersistentDataType.LONG_ARRAY);
        var list = saved == null ? new LongArrayList(2) : new LongArrayList(saved);
        if (list.contains(pos) == add) return;
        if (add) list.add(pos);
        else list.rem(pos);
        if (list.isEmpty()) groups.remove(name);
        else groups.set(name, PersistentDataType.LONG_ARRAY, list.toLongArray());
        if (groups.isEmpty()) data.remove(KEY);
        else data.set(KEY, PersistentDataType.TAG_CONTAINER, groups);
    }
}
