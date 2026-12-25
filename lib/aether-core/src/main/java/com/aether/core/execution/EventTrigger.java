package com.aether.core.execution;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.registry.AssetKey;

import java.util.Objects;

/**
 * Immutable binding associating a trigger identifier with its compiled {@link ActionProgram}.
 */
@ThreadSafe
public record EventTrigger(AssetKey id, ActionProgram program) {

    public EventTrigger {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(program, "program");
    }

    public ActionOutcome execute(ExecutionContext ctx, ActionRuntime runtime) {
        return program.execute(ctx, runtime);
    }
}
