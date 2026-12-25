package com.aether.compat.binder;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.SoftPluginBinder;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Shared base class for optional third-party compatibility modules bound via {@link SoftPluginBinder}.
 * Scope ownership is managed externally by {@code CompatBootstrap.installAll}.
 */
@ThreadSafe
public abstract class AbstractSoftCompatModule implements CompatModule {

    private final String targetPluginName;

    /** Creates a soft compatibility module bound to {@code targetPluginName}. */
    protected AbstractSoftCompatModule(String targetPluginName) {
        this.targetPluginName = Objects.requireNonNull(targetPluginName, "targetPluginName");
    }

    @Override
    public final String targetPluginName() {
        return targetPluginName;
    }

    @Override
    public final ResourceScope.Registration install(CompatContext ctx) {
        Objects.requireNonNull(ctx, "ctx");
        return SoftPluginBinder.bind(ctx.hostPlugin(), targetPluginName, () -> attach(ctx), null);
    }

    /** Attaches integration bridges while {@link #targetPluginName()} is enabled. */
    protected abstract ResourceScope.@Nullable Registration attach(CompatContext ctx);
}
