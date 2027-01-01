package com.aether.gameplay.common;

import java.util.function.Supplier;

/** 标记当前调用链正在模拟 Bukkit 事件。权限提供者仍参与判定，交互处理器不执行真实操作。 */
public final class EventProbe {
    private static final ScopedValue<Boolean> ACTIVE = ScopedValue.newInstance();
    private EventProbe() {}

    public static boolean active() { return ACTIVE.isBound(); }

    public static <T> T evaluate(Supplier<T> probe) {
        return ScopedValue.where(ACTIVE, Boolean.TRUE).call(probe::get);
    }
}
