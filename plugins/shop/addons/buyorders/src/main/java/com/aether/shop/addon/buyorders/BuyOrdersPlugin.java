package com.aether.shop.addon.buyorders;

import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.shop.api.ShopExtensions;

import java.util.List;

/** 在商店封窗前登记本扩展的存量订单检查和撮合规则。 */
public final class BuyOrdersPlugin extends AetherPlugin {
    @Override protected List<Class<?>> requiredServices() {
        return List.of(ShopExtensions.class);
    }

    @Override protected List<Object> components() {
        return List.of((ComponentLifecycle) context -> {
            var service = get(ShopExtensions.class);
            var rules = new BuyOrderRules();
            context.scope().own(service.mount(rules));
            AetherBrigadier.register(this, commands -> service.commands(rules.account(), commands));
        });
    }
}
