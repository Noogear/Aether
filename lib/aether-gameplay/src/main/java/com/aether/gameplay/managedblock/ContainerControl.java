package com.aether.gameplay.managedblock;

import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.engine.item.ContainerPolicy;
import com.aether.engine.item.InventoryProvider;
import com.aether.engine.item.NativeContainers;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/** 每个逻辑容器持有一份独立配置，两半共享同一绑定。 */
public final class ContainerControl {
    private final InventoryProvider provider;
    private final ContainerPolicy automation;
    private final ContainerInteraction interaction;
    private final @Nullable Expansion expansion;
    private final java.util.function.Consumer<Block> mounted;
    private final Runnable unavailable;
    private volatile boolean suspended;

    /** 实体合箱前校验权限，合箱后在同一区域线程绑定新坐标。未配置时不允许扩展。 */
    public interface Expansion {
        boolean permits(Player actor, Block added);
        void joined(Block added);
    }

    public ContainerControl(InventoryProvider provider, ContainerPolicy.Flow initialFlow,
                            ContainerInteraction interaction, @Nullable Expansion expansion) {
        this(provider, initialFlow, interaction, expansion, ignored -> {}, () -> {});
    }

    /** 挂载通知在实体接管完成后、本次区域回调结束前执行。 */
    public ContainerControl(InventoryProvider provider, ContainerPolicy.Flow initialFlow,
                            ContainerInteraction interaction, @Nullable Expansion expansion,
                            java.util.function.Consumer<Block> mounted, Runnable unavailable) {
        this.unavailable = Objects.requireNonNull(unavailable);
        this.mounted = Objects.requireNonNull(mounted);
        this.provider = Objects.requireNonNull(provider);
        // 每个挂载独占一个句柄，两个相同方向的箱子不能互相读取或释放。
        this.automation = new ContainerPolicy(initialFlow);
        this.interaction = Objects.requireNonNull(interaction);
        this.expansion = expansion;
    }

    public ContainerPolicy automation() { return automation; }
    public @Nullable Expansion expansion() { return suspended ? null : expansion; }

    /** 清空库存后保留坐标保护，但在模板切换期间不接管该位置的新实体。回滚时由坐标持有人显式恢复。 */
    public void suspend() {
        automation.update(ContainerPolicy.Flow.CLOSED);
        suspended = true;
    }

    boolean suspended() { return suspended; }

    @RegionThreadOnly
    void restore(Block part) {
        attach(part);
        suspended = false;
    }

    @RegionThreadOnly
    void attach(Block part) {
        try {
            NativeContainers.install(part, provider, automation);
            mounted.accept(part);
        } catch (RuntimeException failure) {
            automation.update(ContainerPolicy.Flow.CLOSED);
            unavailable.run();
            throw failure;
        }
    }

    /** 只在当前区域回调内读写。保留原版双箱槽序，同时核对两个实体的绑定身份。 */
    @RegionThreadOnly
    public Inventory inventory(Block part) {
        return inventory(NativeContainers.physical(part));
    }

    /** 复用调用者已经校验过的物理拓扑，避免交易时重复定位。 */
    @RegionThreadOnly
    public Inventory inventory(Inventory physical) {
        return NativeContainers.stock(physical, automation);
    }

    @RegionThreadOnly
    void open(Player player, Block block) {
        if (suspended) return;
        if (interaction instanceof ContainerInteraction.Custom custom) custom.open(player, block, this);
        else if (interaction == ContainerInteraction.Standard.VANILLA) NativeContainers.open(player, block, automation);
    }
}
