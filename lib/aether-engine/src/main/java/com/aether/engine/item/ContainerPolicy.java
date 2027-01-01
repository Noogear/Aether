package com.aether.engine.item;

/**
 * 同一物理容器的两半共享一份自动化权限。业务在区域操作前切换权限，策略不持有库存和交互回调。
 * 自动化与打开界面是独立的权限，允许取出也不授予原版开箱权。
 */
public final class ContainerPolicy {
    /** 从箱子的视角定义物品流向。 */
    public enum Flow {
        CLOSED(false, false), INPUT(true, false), OUTPUT(false, true), BOTH(true, true);

        final boolean accepts;
        final boolean supplies;

        Flow(boolean accepts, boolean supplies) {
            this.accepts = accepts;
            this.supplies = supplies;
        }
    }

    private volatile Flow flow;

    public ContainerPolicy(Flow flow) {
        update(flow);
    }

    public Flow flow() { return flow; }

    public void update(Flow flow) { this.flow = java.util.Objects.requireNonNull(flow); }
}
