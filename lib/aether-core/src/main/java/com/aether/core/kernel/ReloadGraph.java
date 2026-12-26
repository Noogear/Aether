package com.aether.core.kernel;

import com.aether.core.exec.BackgroundIoExecutor;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Topological DAG planner and two-phase executor for {@link Reloadable} participants.
 * Independent items within the same layer prepare in parallel; commits run in topological order
 * and failures abort prepared handles in reverse order.
 */
public final class ReloadGraph {

    /** Thrown when stage dependencies contain a cycle. */
    public static final class CycleException extends IllegalStateException {
        CycleException(List<StageId> remaining) {
            super("Reload stage dependency cycle detected: " + remaining);
        }
    }

    record Batch(List<Reloadable> items, ResourceScope scope) {}

    private record PreparedEntry(ResourceScope scope, Reloadable reloadable, Reloadable.Prepared prepared) {}

    private static final class StageSlot {
        final StageId id;
        final List<Reloadable> items;
        final List<StageSlot> dependents = new ArrayList<>();
        int inDegree;

        StageSlot(StageId id, List<Reloadable> items) {
            this.id = id;
            this.items = items;
        }
    }

    private ReloadGraph() {}

    /** Partitions {@code items} into parallelizable topological layers by {@link StageId}. */
    public static List<List<Reloadable>> planLayers(List<Reloadable> items) {
        Objects.requireNonNull(items, "items");
        if (items.isEmpty()) return List.of();
        Map<StageId, List<Reloadable>> byStage = new LinkedHashMap<>();
        Map<StageId, Set<StageId>> depsByStage = new HashMap<>();
        for (Reloadable item : items) {
            StageId stage = Objects.requireNonNull(item.stage(), "stage");
            byStage.computeIfAbsent(stage, _ -> new ArrayList<>()).add(item);
            depsByStage.computeIfAbsent(stage, _ -> new LinkedHashSet<>()).addAll(item.dependsOn());
        }
        return sortStagesIntoLayers(byStage, depsByStage);
    }

    /** Executes two-phase prepare/commit across planned layers using {@code ioExecutor} for parallel layers. */
    public static ReloadReport execute(
            List<Reloadable> items,
            ResourceScope nextScope,
            Executor ioExecutor,
            Object commitCloseGate,
            BooleanSupplier isClosed,
            String closedMessage,
            Consumer<Throwable> errorHandler,
            @Nullable Runnable onCommitSuccess
    ) {
        return executeBatches(List.of(new Batch(items, nextScope)), ioExecutor, commitCloseGate,
                isClosed, closedMessage, errorHandler, onCommitSuccess);
    }

    static ReloadReport executeBatches(List<Batch> batches, Executor ioExecutor, Object commitCloseGate,
                                       BooleanSupplier isClosed, String closedMessage,
                                       Consumer<Throwable> errorHandler, @Nullable Runnable onCommitSuccess) {
        long startNanos = System.nanoTime();
        List<Batch> layers = new ArrayList<>();
        try {
            for (var batch : batches) {
                for (var layer : planLayers(batch.items())) layers.add(new Batch(layer, batch.scope()));
            }
        } catch (CycleException ex) {
            return new ReloadReport.Failure("plan", List.of(ex.getMessage()), System.nanoTime() - startNanos);
        }
        List<PreparedEntry> prepared = new ArrayList<>();
        for (var layer : layers) {
            if (isClosed.getAsBoolean()) {
                discard(prepared, 0, errorHandler);
                return new ReloadReport.Failure("closed", List.of(closedMessage), System.nanoTime() - startNanos);
            }
            var errors = prepareLayer(layer.items(), layer.scope(), ioExecutor, prepared, errorHandler);
            if (!errors.isEmpty()) {
                discard(prepared, 0, errorHandler);
                return new ReloadReport.Failure("prepare", errors, System.nanoTime() - startNanos);
            }
        }
        CompletableFuture<ReloadReport> result;
        try {
            var lane = orderDurableCommit(prepared);
            // The caller already owns the preparation lane and may hold its last permit.
            if (lane == ioExecutor) lane = Runnable::run;
            result = CompletableFuture.supplyAsync(() -> commitUnderGate(prepared, commitCloseGate, isClosed,
                    closedMessage, errorHandler, onCommitSuccess, startNanos), lane);
        } catch (RuntimeException failure) {
            discard(prepared, 0, errorHandler);
            return new ReloadReport.Failure("plan", List.of(failure.toString()), System.nanoTime() - startNanos);
        }
        try {
            return result.join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof Error error) throw error;
            throw failure;
        }
    }

    private static List<List<Reloadable>> sortStagesIntoLayers(
            Map<StageId, List<Reloadable>> byStage, Map<StageId, Set<StageId>> depsByStage
    ) {
        Map<StageId, StageSlot> slots = buildStageSlots(byStage, depsByStage);
        List<StageSlot> ready = new ArrayList<>();
        for (StageSlot slot : slots.values()) {
            if (slot.inDegree == 0) ready.add(slot);
        }
        List<List<Reloadable>> layers = new ArrayList<>();
        int placed = 0;
        while (!ready.isEmpty()) {
            ready.sort(Comparator.comparing(s -> s.id));
            List<Reloadable> layer = new ArrayList<>();
            List<StageSlot> nextReady = new ArrayList<>();
            for (StageSlot slot : ready) {
                layer.addAll(slot.items);
                placed++;
                for (StageSlot dep : slot.dependents) {
                    if (--dep.inDegree == 0) nextReady.add(dep);
                }
            }
            layers.add(Collections.unmodifiableList(layer));
            ready = nextReady;
        }
        if (placed != slots.size()) {
            List<StageId> remaining = new ArrayList<>();
            for (StageSlot slot : slots.values()) {
                if (slot.inDegree > 0) remaining.add(slot.id);
            }
            remaining.sort(Comparator.naturalOrder());
            throw new CycleException(remaining);
        }
        return Collections.unmodifiableList(layers);
    }

    private static Map<StageId, StageSlot> buildStageSlots(
            Map<StageId, List<Reloadable>> byStage, Map<StageId, Set<StageId>> depsByStage
    ) {
        Map<StageId, StageSlot> slots = new HashMap<>(byStage.size());
        for (var entry : byStage.entrySet()) {
            slots.put(entry.getKey(), new StageSlot(entry.getKey(), entry.getValue()));
        }
        for (var entry : depsByStage.entrySet()) {
            StageSlot target = slots.get(entry.getKey());
            for (StageId dep : entry.getValue()) {
                StageSlot source = slots.get(dep);
                if (source == null) continue;
                source.dependents.add(target);
                target.inDegree++;
            }
        }
        return slots;
    }

    private static List<String> prepareLayer(
            List<Reloadable> layer,
            ResourceScope nextScope,
            Executor ioExecutor,
            List<PreparedEntry> prepared,
            Consumer<Throwable> errorHandler
    ) {
        if (layer.size() == 1) {
            Reloadable single = layer.getFirst();
            try {
                prepared.add(new PreparedEntry(nextScope, single, single.prepareReload(nextScope)));
                return List.of();
            } catch (Throwable failure) {
                if (failure instanceof Error err) {
                    discard(prepared, 0, errorHandler);
                    throw err;
                }
                return List.of(formatError(single, failure));
            }
        }
        var futures = BackgroundIoExecutor.cooperativeBatch(ioExecutor, layer.size(), index -> {
            var item = layer.get(index);
            try {
                return new PreparedEntry(nextScope, item, item.prepareReload(nextScope));
            } catch (Exception ex) {
                throw new CompletionException(ex);
            }
        });
        return collectFutures(layer, futures, prepared, errorHandler);
    }

    private static List<String> collectFutures(
            List<Reloadable> layer,
            List<CompletableFuture<PreparedEntry>> futures,
            List<PreparedEntry> prepared,
            Consumer<Throwable> errorHandler
    ) {
        List<String> errors = new ArrayList<>();
        Error fatal = null;
        for (int i = 0, n = futures.size(); i < n; i++) {
            try {
                prepared.add(futures.get(i).join());
            } catch (Throwable failure) {
                Throwable cause = failure instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : failure;
                if (cause instanceof Error err) fatal = err;
                else errors.add(formatError(layer.get(i), cause));
            }
        }
        if (fatal != null) {
            discard(prepared, 0, errorHandler);
            throw fatal;
        }
        return errors;
    }

    private static ReloadReport commitUnderGate(
            List<PreparedEntry> prepared,
            Object commitCloseGate,
            BooleanSupplier isClosed,
            String closedMessage,
            Consumer<Throwable> errorHandler,
            @Nullable Runnable onCommitSuccess,
            long startNanos
    ) {
        synchronized (commitCloseGate) {
            if (isClosed.getAsBoolean()) {
                discard(prepared, 0, errorHandler);
                return new ReloadReport.Failure("closed", List.of(closedMessage), System.nanoTime() - startNanos);
            }
            int attempted = 0;
            try {
                for (var entry : prepared) {
                    attempted++;
                    entry.prepared().commit();
                }
            } catch (Throwable failure) {
                discard(prepared, attempted, error -> {
                    if (error != failure) failure.addSuppressed(error);
                });
                String message = attempted == 0 ? failure.toString()
                        : formatError(prepared.get(attempted - 1).reloadable(), failure);
                errorHandler.accept(failure);
                if (failure instanceof Error err) throw err;
                return new ReloadReport.Failure("commit", List.of(message), System.nanoTime() - startNanos);
            }
            notifyCommitted(prepared, onCommitSuccess, errorHandler);
        }
        return new ReloadReport.Success(prepared.size(), System.nanoTime() - startNanos);
    }

    private static void notifyCommitted(List<PreparedEntry> prepared, @Nullable Runnable onCommitSuccess,
                                        Consumer<Throwable> errorHandler) {
        // Publication is final. A failing observer cannot roll back a durable transaction.
        try {
            if (onCommitSuccess != null) onCommitSuccess.run();
        } catch (RuntimeException failure) {
            errorHandler.accept(failure);
        }
        for (var entry : prepared) {
            try {
                entry.prepared().afterCommit();
            } catch (RuntimeException failure) {
                errorHandler.accept(failure);
            }
        }
    }

    private static Executor orderDurableCommit(List<PreparedEntry> prepared) {
        PreparedEntry durable = null;
        for (var entry : prepared) {
            if (!(entry.prepared() instanceof Reloadable.Durable)) continue;
            if (durable != null) throw new IllegalStateException("Multiple independent durable commits in one reload");
            durable = entry;
        }
        if (durable == null) return Runnable::run;
        StageId stage = durable.reloadable().stage();
        for (var entry : prepared) {
            if (entry.scope() == durable.scope() && entry.reloadable().dependsOn().contains(stage)) {
                throw new IllegalStateException("Durable stage must be terminal: " + stage);
            }
        }
        prepared.remove(durable);
        prepared.add(durable);
        return ((Reloadable.Durable) durable.prepared()).commitExecutor();
    }

    private static void discard(List<PreparedEntry> prepared, int attempted, Consumer<Throwable> errorHandler) {
        try (var cleanup = new ResourceScope(errorHandler)) {
            for (var entry : prepared) cleanup.onClose(entry.prepared()::abort);
            for (int i = 0; i < attempted; i++) cleanup.onClose(prepared.get(i).prepared()::rollback);
        }
    }

    private static String formatError(Reloadable item, Throwable failure) {
        String message = failure.getMessage();
        return item.reloadName() + ": " + (message != null ? message : failure.getClass().getSimpleName());
    }
}
