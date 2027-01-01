package com.aether.shop.api;

import com.aether.core.kernel.ResourceScope.Registration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** 玩家在店铺现场保存标识。访问时由扩展解析现行店铺并重新检查现场权限。 */
public interface ShopBookmarks {
    /** 只读取已登记的店铺资料，不远程访问或加载箱子。 */
    interface Directory {
        @Nullable ItemStack preview(Player player, UUID box);
        void visit(Player player, UUID box);
    }

    Registration bind(Directory directory);
    void remember(Player viewer, UUID box, ItemStack sample);
    boolean inbox(Player viewer);
}
