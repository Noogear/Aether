package com.aether.core.execution;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Immutable pre-compiled action sequence supporting continuation-based delays, conditional
 * {@link ActionNode.Branch} blocks, {@link ActionNode.Switch} multi-way dispatch, and
 * single-shot completion callbacks.
 */
@ThreadSafe
public final class ActionProgram {

    public static final ActionProgram EMPTY = new ActionProgram(List.of());

    private static final class RunState {
        final ExecutionContext ctx;
        final ActionRuntime runtime;
        ActionOutcome outcome = ActionOutcome.COMPLETED;
        boolean finished;

        RunState(ExecutionContext ctx, ActionRuntime runtime) {
            this.ctx = ctx;
            this.runtime = runtime;
        }

        void finish(ActionOutcome finalOutcome) {
            if (finished) {
                return;
            }
            finished = true;
            this.outcome = finalOutcome;
            runtime.onComplete(ctx, finalOutcome);
        }
    }

    private final List<ActionNode> nodes;
    private final ActionNode[] nodeArray;
    private final boolean maySuspend;

    private ActionProgram(List<ActionNode> nodes) {
        this.nodes = nodes;
        this.nodeArray = nodes.toArray(ActionNode[]::new);
        this.maySuspend = containsSuspendable(nodes);
    }

    private static boolean containsSuspendable(List<ActionNode> list) {
        for (int i = 0, n = list.size(); i < n; i++) {
            if (isNodeSuspendable(list.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNodeSuspendable(ActionNode node) {
        return switch (node) {
            case ActionNode.Delay ignored -> true;
            case ActionNode.UiAction ignored -> true;
            case ActionNode.Branch br -> br.actions().maySuspend || br.deny().maySuspend;
            case ActionNode.Switch sw -> {
                if (sw.fallback() != null && sw.fallback().maySuspend) {
                    yield true;
                }
                for (ActionProgram prog : sw.cases().values()) {
                    if (prog.maySuspend) {
                        yield true;
                    }
                }
                yield false;
            }
            default -> false;
        };
    }

    public static ActionProgram of(List<? extends ActionNode> nodes) {
        Objects.requireNonNull(nodes, "nodes");
        return nodes.isEmpty() ? EMPTY : new ActionProgram(List.copyOf(nodes));
    }

    public List<ActionNode> nodes() {
        return nodes;
    }

    public boolean isEmpty() {
        return nodes.isEmpty();
    }

    /** Walks every reachable node including nested {@code Branch} and {@code Switch} programs. */
    public void walkNodes(Consumer<ActionNode> visitor) {
        Objects.requireNonNull(visitor, "visitor");
        for (int i = 0, n = nodes.size(); i < n; i++) {
            ActionNode node = nodes.get(i);
            visitor.accept(node);
            if (node instanceof ActionNode.Branch br) {
                br.actions().walkNodes(visitor);
                br.deny().walkNodes(visitor);
            } else if (node instanceof ActionNode.Switch sw) {
                for (ActionProgram sub : sw.cases().values()) sub.walkNodes(visitor);
                if (sw.fallback() != null) sw.fallback().walkNodes(visitor);
            }
        }
    }

    public ActionOutcome execute(ExecutionContext ctx, ActionRuntime runtime) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(runtime, "runtime");
        if (!maySuspend) {
            ActionOutcome result = runSync(nodeArray, ctx, runtime);
            runtime.onComplete(ctx, result);
            return result;
        }
        RunState state = new RunState(ctx, runtime);
        ActionOutcome result = runSlice(nodes, 0, state, null);
        if (result != ActionOutcome.SUSPENDED) {
            state.finish(result);
        }
        return result;
    }

    private static ActionOutcome runSync(ActionNode[] array, ExecutionContext ctx, ActionRuntime runtime) {
        for (int i = 0, n = array.length; i < n; i++) {
            if (ctx.isCancelled()) {
                return ActionOutcome.CANCELLED;
            }
            ActionOutcome step = dispatchSync(array[i], ctx, runtime);
            if (step != null) {
                return step;
            }
        }
        return ctx.isCancelled() ? ActionOutcome.CANCELLED : ActionOutcome.COMPLETED;
    }

    private static @Nullable ActionOutcome dispatchSync(ActionNode node, ExecutionContext ctx, ActionRuntime runtime) {
        if (node instanceof ActionNode.Return) {
            return ActionOutcome.RETURNED;
        }
        if (node instanceof ActionNode.Branch branch) {
            return runSyncChild(branch.condition().test(ctx) ? branch.actions() : branch.deny(), ctx, runtime);
        }
        if (node instanceof ActionNode.Switch sw) {
            ActionProgram chosen = sw.cases().get(ctx.eval(sw.source()));
            ActionProgram target = chosen != null ? chosen : sw.fallback();
            return runSyncChild(target, ctx, runtime);
        }
        executeLeaf(node, ctx, runtime);
        return null;
    }

    private static @Nullable ActionOutcome runSyncChild(
            @Nullable ActionProgram child, ExecutionContext ctx, ActionRuntime runtime
    ) {
        if (child == null || child.nodeArray.length == 0) {
            return null;
        }
        if (child.nodeArray.length == 1 && child.nodeArray[0] instanceof ActionNode.Return) {
            return ActionOutcome.RETURNED;
        }
        ActionOutcome out = runSync(child.nodeArray, ctx, runtime);
        return out == ActionOutcome.COMPLETED ? null : out;
    }

    private ActionOutcome runSlice(
            List<ActionNode> list, int startIndex, RunState state, @Nullable Runnable after
    ) {
        for (int i = startIndex, n = list.size(); i < n; i++) {
            if (state.ctx.isCancelled()) {
                return ActionOutcome.CANCELLED;
            }
            ActionNode node = list.get(i);
            int nextIndex = i + 1;
            ActionOutcome step = dispatchNode(node, list, nextIndex, state, after);
            if (step != null) {
                return step;
            }
        }
        if (after != null) {
            after.run();
            return state.finished ? state.outcome : ActionOutcome.SUSPENDED;
        }
        return ActionOutcome.COMPLETED;
    }

    private @Nullable ActionOutcome dispatchNode(
            ActionNode node, List<ActionNode> list, int nextIndex, RunState state, @Nullable Runnable after
    ) {
        if (node instanceof ActionNode.Return) {
            return ActionOutcome.RETURNED;
        }
        if (node instanceof ActionNode.Delay delay) {
            state.runtime.onBeforeSuspend(state.ctx);
            state.runtime.scheduleDelay(state.ctx, delay.ticks(), () -> resume(list, nextIndex, state, after));
            return ActionOutcome.SUSPENDED;
        }
        if (node instanceof ActionNode.UiAction ui) {
            ActionOutcome out = state.runtime.executeUiAction(
                    state.ctx, ui, () -> resume(list, nextIndex, state, after)
            );
            return out == ActionOutcome.COMPLETED ? null : out;
        }
        if (node instanceof ActionNode.Branch branch) {
            ActionProgram chosen = branch.condition().test(state.ctx) ? branch.actions() : branch.deny();
            return runNested(chosen.nodes(), list, nextIndex, state, after);
        }
        if (node instanceof ActionNode.Switch sw) {
            String key = state.ctx.eval(sw.source());
            ActionProgram chosen = sw.cases().get(key);
            if (chosen == null) {
                chosen = sw.fallback();
            }
            return chosen == null ? null : runNested(chosen.nodes(), list, nextIndex, state, after);
        }
        executeLeaf(node, state.ctx, state.runtime);
        return null;
    }

    private @Nullable ActionOutcome runNested(
            List<ActionNode> nested, List<ActionNode> parent, int nextIndex, RunState state, @Nullable Runnable after
    ) {
        if (nested.isEmpty()) {
            return null;
        }
        ActionOutcome res = runSlice(nested, 0, state, () -> resume(parent, nextIndex, state, after));
        return res == ActionOutcome.COMPLETED ? null : res;
    }

    private void resume(List<ActionNode> list, int startIndex, RunState state, @Nullable Runnable after) {
        if (state.finished) {
            return;
        }
        ActionOutcome res = runSlice(list, startIndex, state, after);
        if (res != ActionOutcome.SUSPENDED) {
            state.finish(res);
        }
    }

    private static void executeLeaf(ActionNode node, ExecutionContext ctx, ActionRuntime runtime) {
        switch (node) {
            case ActionNode.PlayerCmd cmd -> runtime.runPlayerCommand(ctx, cmd.command());
            case ActionNode.ConsoleCmd cmd -> runtime.runConsoleCommand(ctx, cmd.command());
            case ActionNode.Message msg -> runtime.sendMessage(ctx, msg.text());
            case ActionNode.ActionBar bar -> runtime.sendActionBar(ctx, bar.text());
            case ActionNode.Title title -> runtime.showTitle(ctx, title);
            case ActionNode.Sound sound -> runtime.playSound(ctx, sound);
            case ActionNode.SetVar set -> runtime.setVar(ctx, set);
            case ActionNode.ToggleVar tog -> runtime.toggleVar(ctx, tog);
            case ActionNode.IncVar inc -> runtime.incVar(ctx, inc);
            case ActionNode.Branch _, ActionNode.Switch _, ActionNode.Delay _, ActionNode.Return _, ActionNode.UiAction _ ->
                    throw new AssertionError("Non-leaf node reached executeLeaf: " + node);
        }
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        return obj instanceof ActionProgram other && nodes.equals(other.nodes);
    }

    @Override
    public int hashCode() {
        return nodes.hashCode();
    }

    @Override
    public String toString() {
        return "ActionProgram" + nodes;
    }
}
