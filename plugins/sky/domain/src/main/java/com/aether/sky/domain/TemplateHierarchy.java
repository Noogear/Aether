package com.aether.sky.domain;

import com.aether.core.contract.ThreadContracts.ThreadSafe;

/** Authority hierarchy and custom priority checks shared by commands and menus. */
@ThreadSafe
public final class TemplateHierarchy {
    /** Rejection cause returned by hierarchy and priority validation. */
    public enum Violation { NONE, HIERARCHY, PRIORITY }

    public static final int OWNER = 1_000;

    private TemplateHierarchy() {}

    public static Violation checkSuperior(int actor, int target) {
        return checkSuperior(actor, target, 0);
    }

    public static Violation checkSuperior(int actor, int target, int proposed) {
        if (target < 0 || proposed < 0 || actor <= target || actor <= proposed || actor > OWNER) {
            return Violation.HIERARCHY;
        }
        return Violation.NONE;
    }

    public static Violation checkCustom(int priority) {
        return priority <= 0 || priority >= OWNER ? Violation.PRIORITY : Violation.NONE;
    }
}
