package com.aether.sky.domain;

/** Validated persistent states for reservation, publication, recycling and recovery. */
public enum IslandStatus {
    CREATING, ACTIVE, SOFT_DELETED, DELETING, DELETED;

    public boolean locksMembers() {
        return this == ACTIVE || this == CREATING;
    }

    public IslandStatus transition(IslandStatus next) {
        boolean allowed = switch (this) {
            case CREATING -> next == ACTIVE || next == DELETING || next == SOFT_DELETED;
            case ACTIVE -> next == SOFT_DELETED || next == DELETING || next == CREATING;
            case SOFT_DELETED -> next == ACTIVE || next == DELETING || next == CREATING;
            case DELETING -> next == DELETED;
            case DELETED -> false;
        };
        if (!allowed) throw new IllegalStateException(this + " -> " + next);
        return next;
    }
}
