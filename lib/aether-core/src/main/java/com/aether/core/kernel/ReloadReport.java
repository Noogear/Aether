package com.aether.core.kernel;

import java.util.List;
import java.util.Objects;

/** Sealed result of an atomic prepare/commit reload wave. */
public sealed interface ReloadReport permits ReloadReport.Success, ReloadReport.Failure {

    long elapsedNanos();

    /** Successful reload wave summary. */
    record Success(int reloadedCount, long elapsedNanos) implements ReloadReport {
        public Success {
            if (reloadedCount < 0) throw new IllegalArgumentException("reloadedCount cannot be negative");
            if (elapsedNanos < 0L) throw new IllegalArgumentException("elapsedNanos cannot be negative");
        }
    }

    /** Failed reload wave summary with non-blank phase and immutable error list. */
    record Failure(String phase, List<String> errors, long elapsedNanos) implements ReloadReport {
        public Failure {
            Objects.requireNonNull(phase, "phase");
            if (phase.isBlank()) throw new IllegalArgumentException("phase cannot be blank");
            errors = List.copyOf(Objects.requireNonNull(errors, "errors"));
            if (elapsedNanos < 0L) throw new IllegalArgumentException("elapsedNanos cannot be negative");
        }
    }
}
