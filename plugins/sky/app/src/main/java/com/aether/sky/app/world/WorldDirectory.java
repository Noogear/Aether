package com.aether.sky.app.world;

import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.world.VoidWorldGenerator;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Binds managed worlds and resolves their canonical keys and dimension indices. */
public final class WorldDirectory {
    /** Canonical binding for a managed dimension. */
    public record WorldEntry(
            World world, UUID uid, int voidY, String key, String worldName, int index,
            String fullKey, GameModeProfile.Dimension dim
    ) {}

    private record Binding(WorldEntry[] entries, List<World> worlds, List<String> keys, String primary) {
        static final Binding EMPTY = new Binding(new WorldEntry[0], List.of(), List.of(), "");
    }

    private volatile Binding binding = Binding.EMPTY;

    public Collection<World> all() { return binding.worlds; }
    public List<String> keys() { return binding.keys; }
    public String primaryName() { return binding.primary; }
    public void clear() { binding = Binding.EMPTY; }

    /** Resolves a bound Bukkit {@link World} to its canonical dimension key (e.g. {@code sky_nether}), or {@code null} if unmanaged. */
    public @Nullable String canonicalKey(@Nullable World world) {
        var entry = find(world);
        return entry == null ? null : entry.key;
    }

    public @Nullable WorldEntry find(@Nullable World world) {
        if (world == null) return null;
        WorldEntry[] arr = binding.entries;
        for (WorldEntry e : arr) {
            if (e.world == world) return e;
        }
        return null;
    }

    /** Resolves a dimension key, Bukkit world name, or {@code IslandSpot} namespaced key to the canonical key, or {@code null}. */
    public @Nullable String canonicalKey(@Nullable String raw) {
        var entry = find(raw);
        return entry == null ? null : entry.key;
    }

    public @Nullable WorldEntry find(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return null;
        WorldEntry[] arr = binding.entries;
        for (WorldEntry e : arr) {
            if (e.key.equals(raw) || e.worldName.equals(raw) || e.fullKey.equals(raw)) return e;
        }
        return null;
    }

    public String requireCanonicalKey(String raw) {
        String resolved = canonicalKey(raw);
        if (resolved == null) throw new SkyProblem("errors.world");
        return resolved;
    }

    public boolean managed(World world) { return find(world) != null; }

    public boolean managed(UUID id) { return find(id) != null; }

    public @Nullable WorldEntry find(UUID id) {
        for (WorldEntry e : binding.entries) {
            if (e.uid.equals(id)) return e;
        }
        return null;
    }

    public GameModeProfile.@Nullable Dimension dimension(World world) {
        var entry = find(world);
        return entry == null ? null : entry.dim;
    }

    public void bind(AetherPlugin plugin, GameModeProfile profile, World spawn, MessageBundle messages) {
        var specs = profile.dimensions();
        WorldEntry[] next = new WorldEntry[specs.size()];
        World[] list = new World[specs.size()];
        String[] keys = new String[specs.size()];
        String normalKey = null;
        for (int i = 0; i < specs.size(); i++) {
            var spec = specs.get(i);
            var nsk = new NamespacedKey(plugin, spec.name());
            World world = Bukkit.getWorld(nsk);
            if (world == null) {
                world = WorldCreator.ofKey(nsk).environment(spec.environment())
                        .generateStructures(false).generator(new VoidWorldGenerator(spec.biome())).createWorld();
            }
            if (world == null || !world.key().equals(nsk) || !VoidWorldGenerator.isEmptyGenerator(world)) {
                throw new IllegalStateException(messages.text(null, "generator-log", spec.name()));
            }
            if (world.equals(spawn)) throw new IllegalStateException(messages.text(null, "spawn-log"));
            VoidWorldGenerator.applyDefaults(world);
            UUID uid = world.getUID();
            for (int j = 0; j < i; j++) {
                if (next[j].uid.equals(uid)) throw new IllegalStateException("Duplicate dimensions");
            }
            next[i] = new WorldEntry(world, uid, world.getMinHeight() - 2, spec.name(),
                    world.getName(), i, world.key().toString(), spec);
            list[i] = world;
            keys[i] = spec.name();
            if (spec.environment() == World.Environment.NORMAL && normalKey == null) normalKey = spec.name();
        }
        if (normalKey == null) throw new SkyProblem("dimension-log", World.Environment.NORMAL);
        binding = new Binding(next, List.of(list), List.of(keys), normalKey);
    }

    public World byName(String raw) {
        var entry = find(raw);
        if (entry == null) throw new SkyProblem("world-log", raw);
        return entry.world;
    }

    public World byEnvironment(World.Environment env) {
        for (WorldEntry e : binding.entries) {
            if (e.dim.environment() == env) return e.world;
        }
        throw new SkyProblem("dimension-log", env);
    }
}
