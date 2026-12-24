package com.aether.engine.world;

import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;

import java.util.List;
import java.util.Random;

/** Empty terrain with a single registry biome and no vanilla decoration or structures. */
public final class VoidWorldGenerator extends ChunkGenerator {
    private final BiomeProvider provider;

    public VoidWorldGenerator(Biome biome) {
        provider = new BiomeProvider() {
            @Override public Biome getBiome(WorldInfo world, int x, int y, int z) { return biome; }
            @Override public List<Biome> getBiomes(WorldInfo world) { return List.of(biome); }
        };
    }

    @Override public BiomeProvider getDefaultBiomeProvider(WorldInfo world) { return provider; }
    @Override public boolean shouldGenerateNoise() { return false; }
    @Override public boolean shouldGenerateSurface() { return false; }
    @Override public boolean shouldGenerateCaves() { return false; }
    @Override public boolean shouldGenerateDecorations() { return false; }
    @Override public boolean shouldGenerateMobs() { return false; }
    @Override public boolean shouldGenerateStructures() { return false; }

    @Override
    public Location getFixedSpawnLocation(World world, Random random) {
        return new Location(world, 0.5, 80, 0.5);
    }

    public static boolean isEmptyGenerator(World world) {
        if (world.getGenerator() instanceof VoidWorldGenerator) return true;
        var source = ((org.bukkit.craftbukkit.CraftWorld) world).getHandle().getChunkSource().getGenerator();
        if (!(source instanceof net.minecraft.world.level.levelgen.FlatLevelSource flat)) return false;
        var settings = flat.settings();
        return settings.structureOverrides().filter(set -> set.size() == 0).isPresent()
                && settings.getLayersInfo().stream().allMatch(layer -> layer.getBlockState().isAir());
    }

    public static void applyDefaults(World world) {
        world.setGameRule(GameRules.RESPAWN_RADIUS, 0);
        world.setGameRule(GameRules.SPAWN_PATROLS, false);
        world.setGameRule(GameRules.SPAWN_WANDERING_TRADERS, false);
    }
}
