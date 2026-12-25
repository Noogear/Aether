package com.aether.core.kernel;

import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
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

    /** Graph entry binding a {@link Reloadable} to its resolved stage metadata. */
    public record Node(Reloadable reloadable, StageId stage, Set<StageId> dependsOn) {
        public Node {
            Objects.requireNonNull(reloadable, "reloadable");
            Objects.requireNonNull(stage, "stage");
            dependsOn = Set.copyOf(Objects.requireNonNull(dependsOn, "dependsOn"));
        }
    }

    /** Thrown when stage dependencies contain a cycle. */
    public static final class CycleException extends IllegalStateException {
        private final List<StageId> cycle;

        CycleException(List<StageId> cycle) {
            super("Reload stage dependency cycle detected: " + cycle);
            this.cycle = List.copyOf(cycle);
        }

        public List<StageId> cycle() {
            return cycle;
        }
    }

    private record PreparedEntry(Reloadable reloadable, Reloadable.Prepared prepared) {}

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
        if (items.isEmpty()) {
            return List.of();
        }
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
            RevisionScope nextScope,
            Executor ioExecutor,
            Object commitCloseGate,
            BooleanSupplier isClosed,
            String closedMessage,
            Consumer<Throwable> errorHandler,
            @Nullable Runnable onCommitSuccess
    ) {
        long startNanos = System.nanoTime();
        List<List<Reloadable>> layers;
        try {
            layers = planLayers(items);
        } catch (CycleException ex) {
            return new ReloadReport.Failure("plan", List.of(ex.getMessage()), System.nanoTime() - startNanos);
        }
        List<PreparedEntry> prepared = new ArrayList<>(items.size());
        for (List<Reloadable> layer : layers) {
            if (isClosed.getAsBoolean()) {
                abortAll(prepared, errorHandler);
                return new ReloadReport.Failure("closed", List.of(closedMessage), System.nanoTime() - startNanos);
            }
            List<String> layerErrors = prepareLayer(layer, nextScope, ioExecutor, prepared, errorHandler);
            if (!layerErrors.isEmpty()) {
                abortAll(prepared, errorHandler);
                return new ReloadReport.Failure("prepare", layerErrors, System.nanoTime() - startNanos);
            }
        }
        return commitUnderGate(prepared, commitCloseGate, isClosed, closedMessage, errorHandler, onCommitSuccess, startNanos);
    }

    private static List<List<Reloadable>> sortStagesIntoLayers(
            Map<StageId, List<Reloadable>> byStage,
            Map<StageId, Set<StageId>> depsByStage
    ) {
        Map<StageId, StageSlot> slots = buildStageSlots(byStage, depsByStage);
        List<StageSlot> ready = new ArrayList<>();
        for (StageSlot slot : slots.values()) {
            if (slot.inDegree == 0) {
                ready.add(slot);
            }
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
                    if (--dep.inDegree == 0) {
                        nextReady.add(dep);
                    }
                }
            }
            layers.add(Collections.unmodifiableList(layer));
            ready = nextReady;
        }
        if (placed != slots.size()) {
            throw new CycleException(findCycle(slots, depsByStage));
        }
        return Collections.unmodifiableList(layers);
    }

    private static Map<StageId, StageSlot> buildStageSlots(
            Map<StageId, List<Reloadable>> byStage,
            Map<StageId, Set<StageId>> depsByStage
    ) {
        Map<StageId, StageSlot> slots = new HashMap<>(byStage.size());
        for (var entry : byStage.entrySet()) {
            slots.put(entry.getKey(), new StageSlot(entry.getKey(), entry.getValue()));
        }
        for (var entry : depsByStage.entrySet()) {
            StageSlot target = slots.get(entry.getKey());
            for (StageId dep : entry.getValue()) {
                StageSlot source = slots.get(dep);
                if (source == null || source == target) {
                    continue;
                }
                source.dependents.add(target);
                target.inDegree++;
            }
        }
        return slots;
    }

    private static List<StageId> findCycle(Map<StageId, StageSlot> slots, Map<StageId, Set<StageId>> depsByStage) {
        Set<StageId> visited = new HashSet<>();
        Deque<StageId> stack = new ArrayDeque<>();
        Set<StageId> onStack = new HashSet<>();
        List<StageId> candidates = new ArrayList<>();
        for (StageSlot slot : slots.values()) {
            if (slot.inDegree > 0) {
                candidates.add(slot.id);
            }
        }
        candidates.sort(Comparator.naturalOrder());
        for (StageId start : candidates) {
            List<StageId> cycle = dfsCycle(start, slots.keySet(), depsByStage, visited, onStack, stack);
            if (!cycle.isEmpty()) {
                return cycle;
            }
        }
        return candidates;
    }

    private static List<StageId> dfsCycle(
            StageId current,
            Set<StageId> allStages,
            Map<StageId, Set<StageId>> depsByStage,
            Set<StageId> visited,
            Set<StageId> onStack,
            Deque<StageId> stack
    ) {
        visited.add(current);
        onStack.add(current);
        stack.push(current);
        for (StageId dep : depsByStage.getOrDefault(current, Set.of())) {
            if (dep.equals(current) || !allStages.contains(dep)) {
                continue;
            }
            if (onStack.contains(dep)) {
                return extractCycle(stack, dep);
            }
            if (!visited.contains(dep)) {
                List<StageId> nested = dfsCycle(dep, allStages, depsByStage, visited, onStack, stack);
                if (!nested.isEmpty()) {
                    return nested;
                }
            }
        }
        stack.pop();
        onStack.remove(current);
        return List.of();
    }

    private static List<StageId> extractCycle(Deque<StageId> stack, StageId dep) {
        List<StageId> cycle = new ArrayList<>();
        for (StageId node : stack) {
            cycle.add(node);
            if (node.equals(dep)) {
                break;
            }
        }
        Collections.reverse(cycle);
        cycle.add(dep);
        return cycle;
    }

    private static List<String> prepareLayer(
            List<Reloadable> layer,
            RevisionScope nextScope,
            Executor ioExecutor,
            List<PreparedEntry> prepared,
            Consumer<Throwable> errorHandler
    ) {
        if (layer.size() == 1) {
            return prepareSingle(layer.getFirst(), nextScope, prepared, errorHandler);
        }
        List<CompletableFuture<PreparedEntry>> futures = dispatchLayer(layer, nextScope, ioExecutor);
        return joinLayerFutures(layer, futures, prepared, errorHandler);
    }

    private static List<String> prepareSingle(
            Reloadable single,
            RevisionScope nextScope,
            List<PreparedEntry> prepared,
            Consumer<Throwable> errorHandler
    ) {
        try {
            prepared.add(new PreparedEntry(single, single.prepareReload(nextScope)));
            return List.of();
        } catch (Throwable failure) {
            if (failure instanceof Error err) {
                abortAll(prepared, errorHandler);
                throw err;
            }
            return List.of(formatError(single, failure));
        }
    }

    private static List<CompletableFuture<PreparedEntry>> dispatchLayer(
            List<Reloadable> layer, RevisionScope nextScope, Executor ioExecutor
    ) {
        List<CompletableFuture<PreparedEntry>> futures = new ArrayList<>(layer.size());
        for (Reloadable item : layer) {
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return new PreparedEntry(item, item.prepareReload(nextScope));
                } catch (Exception ex) {
                    throw new CompletionException(ex);
                }
            }, ioExecutor));
        }
        return futures;
    }

    private static List<String> joinLayerFutures(
            List<Reloadable> layer,
            List<CompletableFuture<PreparedEntry>> futures,
            List<PreparedEntry> prepared,
            Consumer<Throwable> errorHandler
    ) {
        List<String> errors = new ArrayList<>();
        Error fatal = null;
        for (int i = 0, n = futures.size(); i < n; i++) {
            Reloadable item = layer.get(i);
            try {
                prepared.add(futures.get(i).join());
            } catch (Throwable failure) {
                Throwable cause = failure instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : failure;
                if (cause instanceof Error err) {
                    fatal = err;
                } else {
                    errors.add(formatError(item, cause));
                }
            }
        }
        if (fatal != null) {
            abortAll(prepared, errorHandler);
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
        List<String> errors = new ArrayList<>();
        synchronized (commitCloseGate) {
            if (isClosed.getAsBoolean()) {
                abortAll(prepared, errorHandler);
                return new ReloadReport.Failure("closed", List.of(closedMessage), System.nanoTime() - startNanos);
            }
            for (int i = 0, n = prepared.size(); i < n; i++) {
                PreparedEntry entry = prepared.get(i);
                try {
                    entry.prepared().commit();
                } catch (Throwable failure) {
                    errors.add(formatError(entry.reloadable(), failure));
                    errorHandler.accept(failure);
                    if (failure instanceof Error err) {
                        throw err;
                    }
                }
            }
            if (errors.isEmpty() && onCommitSuccess != null) {
                onCommitSuccess.run();
            }
        }
        long elapsed = System.nanoTime() - startNanos;
        return errors.isEmpty()
                ? new ReloadReport.Success(prepared.size(), elapsed)
                : new ReloadReport.Failure("commit", List.copyOf(errors), elapsed);
    }

    private static void abortAll(List<PreparedEntry> prepared, Consumer<Throwable> errorHandler) {
        for (int i = prepared.size() - 1; i >= 0; i--) {
            try {
                prepared.get(i).prepared().abort();
            } catch (Throwable failure) {
                errorHandler.accept(failure);
                if (failure instanceof Error err) {
                    throw err;
                }
            }
        }
    }

    private static String formatError(Reloadable item, Throwable failure) {
        String message = failure.getMessage();
        return item.reloadName() + ": " + (message != null ? message : failure.getClass().getSimpleName());
    }
}
