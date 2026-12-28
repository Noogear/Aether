package com.aether.sky.app.blueprint;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.item.ItemSpec;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class BlueprintCatalogTest {
    private static Blueprint blueprint(String id, String permission) {
        var placement = new GameModeProfile.Placement(new GameModeProfile.Spawn(0, 3, 0, 0, 0),
                false, false, List.of(), ItemSpec.fromToken("STICK"), true);
        return new Blueprint(id, new GameModeProfile.Display(id, id, "STONE"), permission,
                new GameModeProfile.Pricing(0, null, 0), Map.of(), placement);
    }

    private static <T> T proxy(Class<T> type, String method, Object result) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, actual, args) -> {
            if (method.equals(actual.getName())) return result;
            throw new AssertionError(actual.getName());
        }));
    }

    @Test void profileIdsHavePriorityAndOnlyMissingSavedChoicesFallBack(@TempDir Path folder) throws IOException {
        var primary = blueprint("classic", "");
        var locked = blueprint("vip", "sky.vip");
        var profile = proxy(GameModeProfile.class, "blueprints", List.of(primary, locked));
        var sky = proxy(SkyService.class, "profile", profile);
        Files.createFile(folder.resolve("custom.aeth"));
        Files.createFile(folder.resolve("vip.aeth"));
        Files.createFile(folder.resolve("confirm-classic.aeth"));
        try (var disk = new BackgroundIoExecutor("catalog-test", 1)) {
            var catalog = new BlueprintCatalog(sky, () -> profile, folder, disk);
            catalog.load().join();
            assertSame(locked, catalog.forReset("vip"));
            assertSame(primary, catalog.forReset("deleted"));
            assertEquals("custom", catalog.forReset("custom").id());
            assertThrows(SkyProblem.class, () -> catalog.require("deleted"));
            assertThrows(SkyProblem.class, () -> catalog.validateName("vip"));
            assertEquals(List.of("classic", "vip", "custom"), catalog.options().stream().map(Blueprint::id).toList());
            var player = proxy(Player.class, "hasPermission", false);
            assertThrows(SkyProblem.class, () -> catalog.unlocked(player, "vip"));
            assertEquals(List.of("classic", "custom"), catalog.unlocked(player, "").stream().map(Blueprint::id).toList());
        }
    }
}
