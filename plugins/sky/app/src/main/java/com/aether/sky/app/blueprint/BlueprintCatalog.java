package com.aether.sky.app.blueprint;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
    private final KeyedCoalescer.Ordered<Path> changes = new KeyedCoalescer.Ordered<>();
    private volatile Map<String, Path> custom = new ConcurrentHashMap<>();
    private final AsyncCache<String, ChunkTemplate> cache = Caffeine.newBuilder()
            .maximumWeight(64L << 20).weigher((String id, ChunkTemplate t) -> Math.max(2 << 20, t.estimatedBytes()))
            .expireAfterAccess(Duration.ofMinutes(30)).buildAsync();

    public BlueprintCatalog(AetherPlugin plugin, SkyService sky, Supplier<GameModeProfile> mode) {
        this(sky, mode, plugin.getDataPath().resolve("blueprints"), plugin.io(BackgroundIoExecutor.IoDomain.DISK));
    }

    BlueprintCatalog(SkyService sky, Supplier<GameModeProfile> mode, Path folder, BackgroundIoExecutor disk) {
        this.sky = sky;
        this.mode = mode;
        this.folder = folder;
        this.disk = disk;
    }

    public CompletableFuture<Void> load() {
        return changes.submit(folder, () -> disk.run(() -> {
            try {
                Files.createDirectories(folder);
                Map<String, Path> found = new HashMap<>();
                try (var files = Files.list(folder)) {
                    files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                            .filter(path -> path.getFileName().toString().matches("[a-z0-9_-]{1,40}\\.aeth"))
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
        }));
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
        custom.keySet().stream().filter(id -> !reserved(id)).sorted().map(this::customBlueprint).forEach(list::add);
        return list;
    }

    public List<Blueprint> unlocked(org.bukkit.entity.Player player, String requested) {
        if (!requested.isBlank() && !require(requested).unlocked(player)) throw new SkyProblem("errors.unlock");
        var available = options();
        available.removeIf(option -> !option.unlocked(player));
        if (available.isEmpty()) throw new SkyProblem("errors.unlock");
        return available;
    }

    SkyService sky() { return sky; }

    Blueprint primary() { return mode.get().blueprints().getFirst(); }

    public Blueprint forReset(String id) {
        var matched = find(id);
        return matched == null ? primary() : matched;
    }

    private Blueprint customBlueprint(String id) {
        return new Blueprint(id, new GameModeProfile.Display(id, "custom", "GRASS_BLOCK"),
                "", new GameModeProfile.Pricing(0, null, 0), Map.of(), primary().placement());
    }

    private @Nullable Blueprint find(String id) {
        for (Blueprint option : mode.get().blueprints()) if (option.id().equals(id)) return option;
        return custom.containsKey(id) ? customBlueprint(id) : null;
    }

    public Blueprint require(String id) {
        var matched = find(id);
        if (matched == null) throw new SkyProblem("errors.blueprint", id);
        return matched;
    }

    CompletableFuture<ChunkTemplate> template(String id, World.Environment env) {
        Path path = custom.get(id);
        if (path == null || reserved(id)) return mode.get().template(id, env);
        if (env != World.Environment.NORMAL) {
            return mode.get().customIslandTemplate(env);
        }
        return cache.get(id, (key, ignored) -> ChunkTemplate.loadFromFileAsync(path, disk)).copy();
    }

    CompletableFuture<Void> save(String id, ChunkTemplate template) {
        validateName(id);
        BlueprintGeometry.checkSize(template);
        Path file = folder.resolve(id + ".aeth");
        return changes.submit(folder, () -> template.saveToFileAsync(file, disk).thenRun(() -> {
            custom.put(id, file);
            cache.put(id, CompletableFuture.completedFuture(template));
        }));
    }

    CompletableFuture<Void> delete(String id) {
        validateName(id);
        return changes.submit(folder, () -> disk.run(() -> {
            try {
                Files.delete(editable(id));
                custom.remove(id);
                cache.synchronous().invalidate(id);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }));
    }

    CompletableFuture<Void> rename(String id, String replacement) {
        validateName(id);
        validateName(replacement);
        return changes.submit(folder, () -> disk.run(() -> {
            if (custom.containsKey(replacement)) throw new SkyProblem("errors.blueprint-name");
            Path next = folder.resolve(replacement + ".aeth");
            try {
                Files.move(editable(id), next);
                custom.put(replacement, next);
                custom.remove(id);
                cache.synchronous().invalidate(id);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }));
    }

    private Path editable(String id) {
        Path current = custom.get(id);
        if (current == null) throw new SkyProblem("errors.blueprint", id);
        if (sky.islands().stream().anyMatch(island -> island.blueprint().equals(id))) {
            throw new SkyProblem("schem-in-use", id);
        }
        return current;
    }

    CompletableFuture<Void> clearCache() {
        return load().thenRunAsync(() -> mode.get().clearTemplateCache(), disk);
    }

    Path importPath(String name) {
        if (!name.matches("[a-z0-9_-]{1,40}\\.(schem|nbt)")) throw new SkyProblem("errors.file");
        return folder.resolve(name);
    }
}
