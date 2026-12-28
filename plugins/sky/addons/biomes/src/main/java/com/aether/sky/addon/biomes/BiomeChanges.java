package com.aether.sky.addon.biomes;

import com.aether.engine.world.BiomeFillPlan;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.WorldEditEngine;
import com.aether.gameplay.cooldown.Cooldown;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

final class BiomeChanges {
    private final BiomesPlugin plugin;
    private final SkyService sky;
    private final Cooldown timer;
    private final KeyedCoalescer.SingleFlight<UUID> planning = new KeyedCoalescer.SingleFlight<>();

    BiomeChanges(BiomesPlugin plugin, SkyService sky, Cooldown timer) {
        this.plugin = plugin;
        this.sky = sky;
        this.timer = timer;
    }

    private static final WorldEditEngine.BiomeFillOptions SAFE_FILL = new WorldEditEngine.BiomeFillOptions(false, true, 8);
    private static final ParticleFx.BurstStyle BURST = new ParticleFx.BurstStyle(12, 0.6f, 0.4f, 0.6f, 0.02f);
    private static final Key ACTION = Key.key("sky_biomes", "change");

    record Style(int seconds, @Nullable Sound sound, ParticleFx.@Nullable ParticleSpec particle) {
        static Style of(int seconds, String sound, String particle) {
            Sound tone = sound.isBlank() ? null : Sound.sound(Key.key(sound), Sound.Source.PLAYER, 0.6f, 1.2f);
            if (particle.isBlank()) return new Style(seconds, tone, null);
            Particle type = Particle.valueOf(particle.toUpperCase(Locale.ROOT));
            if (type.getDataType() != Void.class) throw new IllegalArgumentException("Biome particles cannot require data");
            return new Style(seconds, tone, new ParticleFx.ParticleSpec(type, null, 16));
        }
    }

    record Edit(Island island, World world, NamespacedKey key, Biome biome, BiomeArea region) {
        RegionBox box() {
            return new RegionBox(region.x(), world.getMinHeight(), region.z(), region.endX(), world.getMaxHeight() - 1, region.endZ());
        }
    }

    record Prepared(Edit edit, BiomeFillPlan plan) {
        Prepared {
            if (!edit.world.getUID().equals(plan.worldId()) || !edit.box().equals(plan.box())) {
                throw new SkyProblem("errors.stale");
            }
            if (plan.chunkCount() == 0) throw new SkyProblem("addons.biome-unexplored");
        }
    }

    CompletableFuture<Prepared> prepare(Edit edit) {
        edit.region.chunkCount();
        var id = edit.island.id();
        if (planning.busy(id)) throw new SkyProblem("errors.cooldown-busy");
        return planning.run(id, () -> plugin.get(WorldEditEngine.class).planBiomeFill(edit.world, edit.box(), SAFE_FILL)
                .thenApply(plan -> new Prepared(edit, plan)));
    }

    static long cost(long rate, int generated) {
        if (generated == 0) throw new SkyProblem("addons.biome-unexplored");
        if (generated < 0 || generated > BiomeArea.MAX_CHUNKS) throw new SkyProblem("errors.volume");
        return Math.multiplyExact(rate, generated);
    }

    long remaining(UUID island) {
        return plugin.policy().style().seconds() == 0 ? 0 : Math.ceilDiv(timer.remainingNanos(island), 1_000_000_000L);
    }

    CompletableFuture<?> apply(Prepared prepared, Player player, long cost, CurrencyId currency, Style style, Runnable validate) {
        var edit = prepared.edit;
        var id = edit.island.id();
        var actor = player.getUniqueId();
        validate.run();
        return timed(timer, id, style.seconds, () -> sky.spend(actor, id, cost, currency, "biome", ignored -> {
            validate.run();
            return fill(prepared);
        }, session -> {}))
                .thenRun(() -> {
                    committed(prepared, actor, null);
                    if (style.sound == null && style.particle == null) return;
                    plugin.scheduler().runOnEntity(player, () -> {
                        if (!player.getWorld().equals(edit.world)) return;
                        if (style.sound != null) player.playSound(style.sound);
                        if (style.particle != null) plugin.get(ParticleFx.class).burstAsync(edit.world,
                                player.getX(), player.getY() + 1, player.getZ(), style.particle, BURST);
                    }, null);
                });
    }

    // The caller holds the island lock until completion, including a failed charge or edit.
    static CompletableFuture<?> timed(Cooldown timer, UUID island, int seconds, Supplier<CompletableFuture<?>> work) {
        long wait = timer.acquireOrRemainingSeconds(island, seconds);
        if (wait == Cooldown.AT_CAPACITY) throw new SkyProblem("errors.cooldown-busy");
        if (wait > 0) throw new SkyProblem("errors.cooldown", wait);
        return CompletableFuture.completedFuture(work).thenCompose(Supplier::get)
                .whenComplete((v, ex) -> { if (ex != null && seconds > 0) timer.reset(island); });
    }

    CompletableFuture<?> admin(Prepared prepared, @Nullable UUID actor, @Nullable UUID target) {
        return sky.exclusiveSystem(prepared.edit.island, () -> fill(prepared).thenRun(() -> committed(prepared, actor, target)));
    }

    private CompletableFuture<?> fill(Prepared prepared) {
        var edit = prepared.edit;
        var dimension = sky.dimension(edit.world);
        if (dimension == null || !plugin.policy().matches(edit.key, dimension.environment())) {
            throw new SkyProblem("addons.biome-error");
        }
        return plugin.get(WorldEditEngine.class).fillBiomes(edit.world, prepared.plan, edit.biome);
    }

    private void committed(Prepared prepared, @Nullable UUID actor, @Nullable UUID target) {
        var edit = prepared.edit;
        sky.changed(null, edit.island, SkyEvents.Changed.Kind.BIOME, actor);
        sky.audit().recordCustom(edit.island.id(), actor, target, ACTION,
                edit.world.getName() + " " + edit.key + " " + edit.region + " " + prepared.plan.chunkCount() + "/" + prepared.plan.requestedChunks());
    }
}
