package com.aether.core.kernel;

import java.util.List;

/** Sealed result of an atomic prepare/commit reload wave. */
public sealed interface ReloadReport permits ReloadReport.Success, ReloadReport.Failure {

    long elapsedNanos();

    record Success(int reloadedCount, long elapsedNanos) implements ReloadReport {}

    record Failure(String phase, List<String> errors, long elapsedNanos) implements ReloadReport {}
}
