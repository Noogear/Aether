package com.aether.sky.addon.decor;

import com.aether.sky.api.SkyProblem;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertThrows;

class DecorPluginTest {
    @Test
    void onlyGuidesCanUseAnEmptyDefaultLabel() {
        var cfg = new DecorPlugin.Config(32, 0, 8, false, Set.of(DecorPlugin.Action.values()));
        DecorPlugin.validateFields(cfg, DecorPlugin.Action.INTRO, "", "", "");
        assertThrows(SkyProblem.class, () -> DecorPlugin.validateFields(cfg, DecorPlugin.Action.TEXT, "", "", ""));
        assertThrows(SkyProblem.class, () -> DecorPlugin.validateFields(cfg, DecorPlugin.Action.MENU, "123456789", "", ""));
        assertThrows(SkyProblem.class, () -> DecorPlugin.validateFields(cfg, DecorPlugin.Action.TRAVEL, "a\nb", "", ""));
    }
}
