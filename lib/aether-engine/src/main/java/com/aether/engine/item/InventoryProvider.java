package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import org.bukkit.block.Block;
import org.bukkit.inventory.Inventory;

/**
 * 一个逻辑容器的库存来源。绑定方直接传入提供者，漏斗和菜单共用已绑定槽位。
 * 每个逻辑容器独占自己的自动化策略，双箱两端使用同一个提供者和策略。
 */
public sealed interface InventoryProvider {
    /** 原版方块实体的 Items 是唯一库存，容量由方块及其配对状态决定。 */
    enum Vanilla implements InventoryProvider { INSTANCE }

    /**
     * 每个物理方块接管时在所属区域调用一次。返回预先准备好的、该区域独占的 Bukkit 自定义箱子库存。
     * 双箱两端必须返回同一库存，按原版左右顺序分段。提供者负责生命周期与持久化。
     * 不得在这里阻塞、返回快照、使用另一个实体容器或跨 Folia 区域共享可变槽位。
     */
    @FunctionalInterface
    non-sealed interface Custom extends InventoryProvider {
        @RegionThreadOnly
        Inventory resolve(Block part);
    }
}
