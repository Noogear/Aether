package com.aether.sky.addon.decor;

import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.sky.api.SkyService;
import org.bukkit.Material;

import java.util.List;

/** Registers the island sign and guide editor and its scene lifecycle. */
public final class DecorPlugin extends AetherPlugin {
    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        var sky = get(SkyService.class);
        sky.permission(DecorService.MANAGE, "manage");
        var scope = ctx.scope();
        var service = scope.own(new DecorService(this, sky));
        registerListener(service);
        scope.own(sky.initialize("sky_decor", service::load));
        scope.own(sky.commands().player("decor", service::command));
        scope.own(sky.views().extension(this, "sky_decor:edit", Material.ARMOR_STAND, "addons.decor", "decor"));
        scope.own(sky.views().register(this, "ornament"));
        scope.own(sky.views().submission("apply_decor", service::apply));
    }
}
