package com.aether.core.execution;

/**
 * Host runtime callbacks driving side effects for an {@link ActionProgram}.
 */
public interface ActionRuntime {

    void runPlayerCommand(ExecutionContext ctx, CompiledText command);

    void runConsoleCommand(ExecutionContext ctx, CompiledText command);

    void sendMessage(ExecutionContext ctx, CompiledText text);

    void sendActionBar(ExecutionContext ctx, CompiledText text);

    void showTitle(ExecutionContext ctx, ActionNode.Title title);

    void playSound(ExecutionContext ctx, ActionNode.Sound sound);

    void scheduleDelay(ExecutionContext ctx, long ticks, Runnable continuation);

    default void setVar(ExecutionContext ctx, ActionNode.SetVar setVar) {
        String value = setVar.mathExpr() != null
                ? setVar.mathExpr().formatValue(ctx)
                : ctx.eval(setVar.value());
        ctx.setVar(setVar.key(), value);
    }

    default void toggleVar(ExecutionContext ctx, ActionNode.ToggleVar toggleVar) {
        String cur = ctx.getVarString(toggleVar.key());
        ctx.setVar(toggleVar.key(), "true".equalsIgnoreCase(cur) ? "false" : "true");
    }

    default void incVar(ExecutionContext ctx, ActionNode.IncVar incVar) {
        String raw = ctx.getVarString(incVar.key());
        Double cur = raw != null ? ConditionExpr.parseFiniteDouble(raw.strip()) : null;
        double next = Math.max(incVar.min(), Math.min(incVar.max(), (cur != null ? cur : 0.0D) + incVar.delta()));
        String formatted = (incVar.integerStep() && next == Math.rint(next))
                ? String.valueOf((long) next) : String.valueOf(next);
        ctx.setVar(incVar.key(), formatted);
    }

    default ActionOutcome executeUiAction(
            ExecutionContext ctx, ActionNode.UiAction action, Runnable continuation
    ) {
        throw new UnsupportedOperationException("ActionRuntime does not support UiAction: " + action.getClass().getName());
    }

    default void onBeforeSuspend(ExecutionContext ctx) {}

    default void onComplete(ExecutionContext ctx, ActionOutcome outcome) {}
}
