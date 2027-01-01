package com.aether.shop.api;

import com.aether.core.kernel.ResourceScope.Registration;
import io.papermc.paper.command.brigadier.Commands;

/** 注册窗口内绑定独立扩展。迁移和分户恢复均成功才允许进入。 */
public interface ShopExtensions {
    Registration mount(TradeBoard board);
    void commands(ShopEscrow.Account account, Commands dispatcher);
}
