package com.aether.sky.domain;

/** Authority checks shared by commands and menu actions. */
public final class RoleLadder {
    public static final int OWNER = 1_000;
    private RoleLadder() {}

    public static void requireSuperior(int actor, int target, int proposed) {
        if (actor <= target || actor <= proposed || actor > OWNER || proposed < 0) {
            throw new IllegalArgumentException("errors.hierarchy");
        }
    }

    public static void requireCustom(int priority) {
        if (priority <= 0 || priority >= OWNER) throw new IllegalArgumentException("errors.priority");
    }
}
