package com.aether.gameplay.managedblock;

import com.aether.core.kernel.ResourceScope;
import java.util.concurrent.CompletableFuture;

/** 单个容器坐标的生命周期。未加载的区块在登记后由区块加载回调接管。 */
public interface ContainerMount extends ResourceScope.Registration {
    /** 该坐标已被其他挂载持有。本次申请没有取得句柄。 */
    final class Occupied extends IllegalStateException {
        Occupied(long pos) { super("Container position occupied: " + pos); }
    }

    /** 已加载区块在实体接管后完成，未加载时在地址保留后完成。 */
    CompletableFuture<Void> ready();
    /** 实体恢复原版、标记清除并解除保护后完成。重复调用共享同一结果。 */
    CompletableFuture<Void> release();
    @Override default void close() { release(); }
}
