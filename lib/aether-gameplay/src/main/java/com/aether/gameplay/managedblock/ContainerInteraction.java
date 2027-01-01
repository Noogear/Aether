package com.aether.gameplay.managedblock;

import org.bukkit.block.Block;
import org.bukkit.entity.Player;

/** 只决定玩家如何打开容器。库存来源、漏斗权限及合箱授权各自独立。 */
public sealed interface ContainerInteraction {
    /** 使用原版箱子窗口访问实际槽位，或完全禁止玩家开箱。 */
    enum Standard implements ContainerInteraction { VANILLA, DENY }

    /** 主手右键回调。先核验业务权限，按需通过 control.inventory(block) 取得实时库存。 */
    @FunctionalInterface
    non-sealed interface Custom extends ContainerInteraction {
        void open(Player player, Block block, ContainerControl control);
    }
}
