package com.aether.shop.addon.auction;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.shop.api.ShopExtensions;

import java.util.List;

/** 在商店封窗前登记本扩展的存量订单检查、可重载竞价规则与手续费配置。 */
public final class AuctionPlugin extends AetherPlugin {
    @Override protected List<Class<?>> requiredServices() {
        return List.of(ShopExtensions.class);
    }

    @Override protected List<Object> components() {
        return List.of((ComponentLifecycle) context -> {
            var config = ConfigHandle.ofCodec("auction-config", getDataPath().resolve("config.yml"), AuctionRules.CODEC)
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                    .defaultResource(() -> getResource("config.yml")).build();
            context.registerReloadable(config);
            var service = get(ShopExtensions.class);
            var rules = new AuctionRules(config::get);
            context.scope().own(service.mount(rules));
            AetherBrigadier.register(this, commands -> service.commands(rules.account(), commands));
        });
    }
}
