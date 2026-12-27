package com.aether.sky.app.blueprint;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.World;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Resolves island blueprints and their dimension templates. */
public final class BlueprintCatalog {
    private final SkyService sky;
    private final Supplier<GameModeProfile> mode;
    private final Path folder;
    private final BackgroundIoExecutor disk;
    private volatile Map<String, Path> custom = new ConcurrentHashMap<>();
    private final AsyncCache<String, ChunkTemplate> cache = Caffeine.newBuilder()
            .maximumSize(32).expireAfterAccess(Duration.ofMinutes(30)).buildAsync();

    public BlueprintCatalog(AetherPlugin plugin, SkyService sky, Supplier<GameModeProfile> mode) {
        this.sky = sky;
        this.mode = mode;
        folder = plugin.getDataPath().resolve("blueprints");
        disk = plugin.io(BackgroundIoExecutor.IoDomain.DISK);
    }

    public CompletableFuture<Void> load() {
        return disk.run(() -> {
            try {
                Files.createDirectories(folder);
                Map<String, Path> found = new HashMap<>();
                try (var files = Files.list(folder)) {
                    files.filter(path -> path.getFileName().toString().matches("[a-z0-9_-]{1,40}\\.aeth"))
                            .forEach(path -> {
                                String id = path.getFileName().toString().split("\\.")[0];
                                if (!reserved(id)) found.put(id, path);
                            });
                }
                custom = new ConcurrentHashMap<>(found);
                cache.synchronous().invalidateAll();
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }

    void validateName(String id) {
        if (!id.matches("[a-z0-9_-]{1,40}") || reserved(id)) throw new SkyProblem("errors.blueprint-name");
    }

    private boolean reserved(String id) {
        if (id.equals("exit") || id.startsWith("confirm-")) return true;
        GameModeProfile profile = sky.profile();
        if (profile == null) return false;
        for (Blueprint b : profile.blueprints()) {
            if (b.id().equals(id)) return true;
        }
        return false;
    }

    public List<Blueprint> options() {
        List<Blueprint> list = new ArrayList<>(mode.get().blueprints());
        custom.keySet().stream().sorted().map(BlueprintCatalog::customBlueprint).forEach(list::add);
        return list;
    }

    private static Blueprint customBlueprint(String id) {
        return new Blueprint(id, new GameModeProfile.Display(id, "custom", "GRASS_BLOCK"),
                "", new GameModeProfile.Pricing(0, null, 0), Map.of());
    }

    public Blueprint require(String id) {
        for (Blueprint option : mode.get().blueprints()) if (option.id().equals(id)) return option;
        if (custom.containsKey(id)) return customBlueprint(id);
        throw new SkyProblem("errors.blueprint", id);
    }

    CompletableFuture<ChunkTemplate> template(String id, World.Environment env) {
        Path path = custom.get(id);
        if (path == null) return mode.get().template(id, env);
        if (env != World.Environment.NORMAL) {
            return mode.get().customIslandTemplate(env);
        }
        return cache.get(id, (key, ignored) -> ChunkTemplate.loadFromFileAsync(path, disk)).copy();
    }

    CompletableFuture<Void> save(String id, ChunkTemplate template) {
        Path file = folder.resolve(id + ".aeth");
        return template.saveToFileAsync(file, disk).thenRun(() -> {
            custom.put(id, file);
            cache.put(id, CompletableFuture.completedFuture(template));
        });
    }

    Path importPath(String name) {
        if (!name.matches("[a-z0-9_-]{1,40}\\.(schem|nbt)")) throw new SkyProblem("errors.file");
        return folder.resolve(name);
    }
}
