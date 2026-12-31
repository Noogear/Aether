package com.aether.sky.app.ui;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.sky.api.SkyCommandRegistry;
import com.aether.sky.api.SkyViews;
import com.aether.sky.app.runtime.SkyRuntime;

import java.util.UUID;

/** Owns the player and administrator command trees and their menu bindings. */
public final class SkyUi implements SkyRuntime.UserInterface {
    final SkyRuntime runtime;
    final SkyCommandRouter commands;
    final AdminCommands adminCommands;
    final IslandMenus menus;
    final TeamCommands team;
    final HomeCommands homes;
    final IslandSettingsCommands settings;

    public SkyUi(SkyRuntime runtime) {
        this.runtime = runtime;
        commands = new SkyCommandRouter(this);
        adminCommands = new AdminCommands(this);
        menus = new IslandMenus(this);
        team = new TeamCommands(this);
        homes = new HomeCommands(this);
        settings = new IslandSettingsCommands(this);
    }

    @Override public SkyCommandRegistry commands() { return commands; }
    @Override public SkyViews views() { return menus; }

    @Override
    public void install(ResourceScope scope) {
        commands.group(SkyCommandRouter.Group.TEAM, () -> team.install(commands));
        commands.group(SkyCommandRouter.Group.ISLAND, () -> {
            settings.install();
            homes.install();
            new IslandCommands(this).install(scope);
        });
        commands.group(SkyCommandRouter.Group.ACCESS, new PermissionCommands(this)::install);
        adminCommands.install(commands);
        commands.install();
        menus.install(scope);
        runtime.plugin.registerListener(team.chat);
    }

    @Override
    public void refresh(UUID id) {
        menus.refresh(id);
        runtime.plugin.get(MenuRefreshBus.class).publish(IslandMenus.HUB);
    }
}
