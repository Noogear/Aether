package com.aether.sky.domain;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import java.util.Set;

/** Validated persistent states for creation, active serving, maintenance, recycling and deletion. */
@ThreadSafe
public enum IslandStatus {
    CREATING, ACTIVE, MUTATING, QUARANTINED, SOFT_DELETED, DELETING, DELETED;

    public boolean locksMembers() {
        return this == ACTIVE || this == CREATING || this == MUTATING || this == QUARANTINED;
    }

    public IslandStatus transition(IslandStatus next) {
        Set<IslandStatus> allowed = switch (this) {
            case CREATING -> Set.of(ACTIVE, QUARANTINED, DELETING, SOFT_DELETED);
            case ACTIVE -> Set.of(MUTATING, QUARANTINED, SOFT_DELETED, DELETING);
            case MUTATING -> Set.of(ACTIVE, QUARANTINED, SOFT_DELETED, DELETING);
            case QUARANTINED -> Set.of(ACTIVE, DELETING);
            case SOFT_DELETED -> Set.of(MUTATING, ACTIVE, DELETING);
            case DELETING -> Set.of(DELETED);
            case DELETED -> Set.of();
        };
        if (!allowed.contains(next)) throw new IllegalStateException(this + " -> " + next);
        return next;
    }
}
