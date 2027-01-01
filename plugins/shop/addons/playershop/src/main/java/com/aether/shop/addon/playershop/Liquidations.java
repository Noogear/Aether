package com.aether.shop.addon.playershop;

import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.shop.api.RegionLiquidationCoordinator;
import com.aether.shop.api.ShopStorage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 岛屿冻结与交易共用串行入口，快照过滤同时包含本轮准备区和已提交坐标。 */
final class Liquidations implements RegionLiquidationCoordinator {
    private static final int MOUNT_BATCH = 128;
    private final Map<UUID, UUID> frozen = new ConcurrentHashMap<>();
    final ShopGate gate = new ShopGate();
    private final KeyedCoalescer.Ordered<UUID> queue = new KeyedCoalescer.Ordered<>();
    private final CompletableFuture<BoxStore> database = new CompletableFuture<>();
    private final PlayerShopPlugin plugin;
    final BoxIndex index;

    Liquidations(PlayerShopPlugin plugin, BoxIndex index) {
        this.plugin = plugin;
        this.index = index;
    }

    CompletableFuture<Void> install(BoxStore store) {
        return store.migrate().thenCompose(v -> store.frozen()).thenCompose(rows -> {
            for (var row : rows) {
                gate.freeze(row.island(), row.operation());
                frozen.put(row.operation(), row.island());
            }
            return completedFuture(store);
        }).whenComplete((db, error) -> {
            if (error == null) database.complete(db);
            else database.completeExceptionally(error);
        }).thenAccept(v -> {});
    }

    @Override public CompletableFuture<Void> initialized() { return database.thenAccept(db -> {}); }

    CompletableFuture<Void> mount() {
        return database.thenCompose(db -> mount(db, "")).thenRun(index::publish);
    }

    private CompletableFuture<Void> mount(BoxStore db, String after) {
        return db.load(after, MOUNT_BATCH).thenCompose(rows -> mount(rows).thenCompose(v ->
                rows.size() == MOUNT_BATCH ? mount(db, rows.getLast().box().id().toString()) : completedFuture(null)));
    }

    private CompletableFuture<Void> mount(List<BoxStore.Saved> rows) {
        return plugin.scheduler().supplyGlobal(() -> {
            var pending = new ArrayList<CompletableFuture<Void>>(rows.size());
            for (var row : rows) {
                var ready = completedFuture(row).thenCompose(index::bind).handle((v, error) -> {
                    if (error != null) plugin.getSLF4JLogger().error("Shop {} isolated during mount", row.box().id(), error);
                    else index.available(row.box(), row.state().equals("ACTIVE") && !gate.blocked(row.box()));
                    return (Void) null;
                });
                pending.add(ready);
            }
            return CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new));
        }).thenCompose(tasks -> tasks);
    }

    CompletableFuture<Void> recover(ShopStorage service) {
        var chain = CompletableFuture.<Void>completedFuture(null);
        for (var entry : frozen.entrySet()) {
            UUID id = entry.getKey();
            chain = chain.thenCompose(v -> service.committed(entry.getValue(), id)
                    .thenCompose(ok -> ok == null ? completedFuture(null) : ok ? commit(id) : abort(id)));
        }
        return chain;
    }

    <T> CompletableFuture<T> exclusive(Box box, Supplier<CompletableFuture<T>> action) {
        return gate.run(box, action);
    }

    <T> CompletableFuture<T> trade(Box box, Supplier<CompletableFuture<T>> action) {
        return gate.run(box, () -> {
            if (!index.accessible(box)) throw new IllegalStateException("Shop unavailable");
            index.available(box, false);
            return completedFuture(true).thenCompose(v -> action.get()).thenApply(result -> {
                index.available(box, true);
                return result;
            }).exceptionallyCompose(error -> database.thenCompose(db -> db.active(box)).thenCompose(active -> {
                if (active) index.available(box, true);
                return CompletableFuture.failedFuture(error);
            }));
        });
    }

    CompletableFuture<Box> expand(Box box, long adjacent, CompletableFuture<Void> mounted) {
        return gate.run(box, () -> mounted.thenCompose(v -> database.thenCompose(db -> db.expand(box, adjacent))));
    }

    @Override public CompletableFuture<Void> resume(UUID id) {
        var box = index.find(id);
        if (box == null) return completedFuture(null);
        return database.thenCompose(db -> db.active(box)).thenAccept(enabled ->
                index.available(box, enabled && !gate.blocked(box)));
    }

    @Override public boolean available() { return plugin.online(); }

    @Override public CompletableFuture<Void> stage(Change change) {
        UUID id = change.operation();
        return database.thenCompose(db -> queue.submit(change.island(), () -> {
            var empty = gate.freeze(change.island(), id);
            frozen.put(id, change.island());
            return empty.thenCompose(v -> db.freeze(change)).thenCompose(boxes -> {
                var chain = CompletableFuture.<Void>completedFuture(null);
                for (var row : boxes) {
                    var box = row.box();
                    index.available(box, false);
                    if ("DRAIN".equals(row.state())) {
                        chain = chain.thenCompose(v -> drain(db, box, id));
                    }
                }
                return chain;
            });
        })).exceptionallyCompose(error -> abort(id).thenCompose(v -> CompletableFuture.failedFuture(error)));
    }

    private CompletableFuture<Void> drain(BoxStore db, Box box, UUID id) {
        return index.access(box, Box::contents).thenCompose(slots -> db.reserve(box, id, slots)
                .thenCompose(v -> index.access(box, inventory -> {
                    if (!slots.equals(Box.contents(inventory))) throw new IllegalStateException("Stock changed");
                    inventory.clear();
                    return true;
                })).thenCompose(v -> db.drained(box, id)).thenRun(() -> index.suspend(box)));
    }

    @Override public CompletableFuture<Void> commit(UUID id) {
        return complete(id, true);
    }

    @Override public CompletableFuture<Void> abort(UUID id) {
        return complete(id, false);
    }

    private CompletableFuture<Void> complete(UUID id, boolean commit) {
        return database.thenCompose(db -> {
            var key = frozen.get(id);
            if (key == null) return completedFuture(null);
            return queue.submit(key, () -> db.pending(id).thenCompose(batch -> {
                if (commit) return commit(db, batch);
                var chain = CompletableFuture.<Void>completedFuture(null);
                for (var row : batch) chain = chain.thenCompose(v -> restore(db, row));
                return chain;
            }).thenCompose(v -> db.activeOn(key)).thenAccept(active -> {
                gate.release(key, id, active, box -> index.available(box, true));
                frozen.remove(id, key);
            }));
        });
    }

    private CompletableFuture<Void> commit(BoxStore db, List<BoxStore.Pending> batch) {
        long time = System.currentTimeMillis();
        return db.pool().writeVoidAsync(s -> {
            for (var row : batch) db.settle(s, row, time);
        }).thenCompose(v -> {
            var releases = new ArrayList<CompletableFuture<Void>>();
            for (var row : batch) {
                var box = row.box();
                if ("TRANSFER".equals(row.state())) {
                    var next = new Box(box.id(), Objects.requireNonNull(row.successor()), box.island(),
                            box.address(), box.terms(), box.version() + 1);
                    if (index.find(box.id()) != null) index.change(box, next, false);
                } else {
                    releases.add(index.remove(box.id()));
                }
            }
            return CompletableFuture.allOf(releases.toArray(CompletableFuture[]::new));
        });
    }

    private CompletableFuture<Void> restore(BoxStore db, BoxStore.Pending row) {
        Box box = row.box();
        String op = row.operation().toString();
        boolean drained = row.state().equals("STAGED_LIQUIDATION");
        if (!drained && !row.state().equals("TRANSFER") && !row.state().equals("DRAIN")) {
            return quarantine(db, row);
        }
        var work = drained ? db.pool().writeAsync(s -> {
            BoxStore.phase(s, box, op, row.state(), "RESTORING");
            return BoxStore.slots(s, box, op);
        }).thenCompose(slots -> index.restore(box, slots)) : completedFuture(true);
        return work.thenCompose(v -> db.finishRestore(row))
                .exceptionallyCompose(error -> {
                    if (!drained) return CompletableFuture.failedFuture(error);
                    plugin.getSLF4JLogger().error("Could not confirm physical restore {}", op, error);
                    return quarantine(db, row);
                });
    }

    private CompletableFuture<Void> quarantine(BoxStore db, BoxStore.Pending row) {
        return db.freezeUnknown(row).thenRun(() ->
                plugin.getSLF4JLogger().warn("Container {} operation {} quarantined for admin audit", row.box().id(), row.operation()));
    }
}
