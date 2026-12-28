package com.aether.sky.app.integration;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** One cold-name lookup per visible map generation, plus owner transfers and renamed sessions. */
final class MapOwners {
    private static final Logger LOG = LoggerFactory.getLogger(MapOwners.class);
    private final CompletableFuture<Map<UUID, String>> initial;
    private final ConcurrentHashMap<UUID, String> recent = new ConcurrentHashMap<>();

    MapOwners(CompletableFuture<Map<UUID, String>> source) {
        initial = source.exceptionally(failure -> {
            LOG.warn("Cannot load island owner names", failure);
            return Map.of();
        });
    }

    boolean ready(Runnable retry) {
        if (initial.isDone()) return true;
        initial.thenRun(retry);
        return false;
    }

    boolean ready() { return initial.isDone(); }

    String name(SkyService sky, UUID owner) {
        String session = sky.playerName(owner);
        String stored = initial.getNow(Map.of()).get(owner);
        if (session != null && !session.isBlank()) {
            if (!session.equals(stored) || recent.containsKey(owner)) recent.put(owner, session);
            return session;
        }
        var name = recent.getOrDefault(owner, stored);
        return name == null || name.isBlank() ? owner.toString() : name;
    }

    void joined(UUID owner, String name) {
        recent.put(owner, name);
    }

    void forget(UUID owner) { recent.remove(owner); }

    void remember(SkyService sky, Island island, Consumer<UUID> refresh) {
        UUID owner = island.owner();
        if (sky.playerName(owner) != null || recent.containsKey(owner)) return;
        sky.resolvePlayerName(owner).whenComplete((value, failure) -> {
            if (failure != null) {
                LOG.warn("Cannot load transferred owner {}", owner, failure);
                return;
            }
            if (value == null || value.isBlank()) return;
            var current = sky.island(island.id());
            if (current != null && current.owner().equals(owner) && recent.putIfAbsent(owner, value) == null) {
                refresh.accept(island.id());
            }
        });
    }
}
