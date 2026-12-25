package com.aether.engine.spatial;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ZeroAlloc;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Consumer;

/**
 * Proximity queries over nearby players backed directly by Moonrise {@link NearbyPlayers}.
 * Includes a conservative 1-chunk margin on bucket selection and falls back to world players for radii
 * exceeding Moonrise area buckets so edge or long-range viewers are never silently missed.
 */
@HotPath
@ZeroAlloc
@RegionThreadOnly
public final class NearbyPlayerQuery {

    private static final int CHUNK_MARGIN_BLOCKS = 16;

    /** Callback receiving a matched nearby player and pre-computed squared Euclidean distance. */
    @FunctionalInterface
    public interface PlayerDistanceConsumer {
        void accept(Player player, double distanceSq);
    }

    private NearbyPlayerQuery() {}

    /** Iterates all players whose view distance covers the given chunk (zero list copy). */
    public static int forEachInChunkView(World world, int chunkX, int chunkZ, Consumer<Player> consumer) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        TickThread.ensureTickThread(level, chunkX, chunkZ, "Cannot query chunk viewers off owning region thread");
        ReferenceList<ServerPlayer> list = ((ChunkSystemServerLevel) level)
                .moonrise$getNearbyPlayers()
                .getPlayersByChunk(chunkX, chunkZ, NearbyMapType.VIEW_DISTANCE);
        return dispatchAll(list, consumer);
    }

    /** Iterates all players within Euclidean {@code radius} of {@code (x, y, z)} using Moonrise area buckets. */
    public static int forEachWithinRadius(
            World world,
            double x,
            double y,
            double z,
            double radius,
            Consumer<Player> consumer
    ) {
        return forEachWithinRadiusWithDistanceSq(world, x, y, z, radius, (player, ignored) -> consumer.accept(player));
    }

    /** Iterates all players within Euclidean {@code radius}, forwarding the already-computed {@code distanceSq}. */
    public static int forEachWithinRadiusWithDistanceSq(
            World world,
            double x,
            double y,
            double z,
            double radius,
            PlayerDistanceConsumer consumer
    ) {
        if (!Double.isFinite(radius) || radius < 0.0D) {
            throw new IllegalArgumentException("radius must be finite and >= 0: " + radius);
        }
        ServerLevel level = ((CraftWorld) world).getHandle();
        int cx = ((int) Math.floor(x)) >> 4;
        int cz = ((int) Math.floor(z)) >> 4;
        TickThread.ensureTickThread(level, cx, cz, "Cannot query nearby players off owning region thread");
        double radiusSq = radius * radius;
        NearbyMapType bucket = selectSafeBucket(radius);
        if (bucket == null) {
            return scanWorldPlayers(level, x, y, z, radiusSq, consumer);
        }
        ReferenceList<ServerPlayer> list = ((ChunkSystemServerLevel) level)
                .moonrise$getNearbyPlayers()
                .getPlayersByChunk(cx, cz, bucket);
        return scanBucket(list, x, y, z, radiusSq, consumer);
    }

    private static int scanBucket(
            @Nullable ReferenceList<ServerPlayer> list,
            double x,
            double y,
            double z,
            double radiusSq,
            PlayerDistanceConsumer consumer
    ) {
        if (list == null) {
            return 0;
        }
        int size = list.size();
        if (size == 0) {
            return 0;
        }
        ServerPlayer[] raw = list.getRawDataUnchecked();
        int matched = 0;
        for (int i = 0; i < size; i++) {
            ServerPlayer player = raw[i];
            double distSq = player.distanceToSqr(x, y, z);
            if (distSq <= radiusSq) {
                consumer.accept(player.getBukkitEntity(), distSq);
                matched++;
            }
        }
        return matched;
    }

    private static int scanWorldPlayers(
            ServerLevel level,
            double x,
            double y,
            double z,
            double radiusSq,
            PlayerDistanceConsumer consumer
    ) {
        List<ServerPlayer> players = level.players();
        int matched = 0;
        for (int i = 0, n = players.size(); i < n; i++) {
            ServerPlayer player = players.get(i);
            double distSq = player.distanceToSqr(x, y, z);
            if (distSq <= radiusSq) {
                consumer.accept(player.getBukkitEntity(), distSq);
                matched++;
            }
        }
        return matched;
    }

    private static int dispatchAll(@Nullable ReferenceList<ServerPlayer> list, Consumer<Player> consumer) {
        if (list == null) {
            return 0;
        }
        int size = list.size();
        if (size == 0) {
            return 0;
        }
        ServerPlayer[] raw = list.getRawDataUnchecked();
        for (int i = 0; i < size; i++) {
            consumer.accept(raw[i].getBukkitEntity());
        }
        return size;
    }

    private static @Nullable NearbyMapType selectSafeBucket(double radius) {
        double safeRadius = radius + CHUNK_MARGIN_BLOCKS;
        if (safeRadius <= NearbyPlayers.GENERAL_REALLY_SMALL_AREA_VIEW_DISTANCE_BLOCKS) {
            return NearbyMapType.GENERAL_REALLY_SMALL;
        }
        if (safeRadius <= NearbyPlayers.GENERAL_SMALL_AREA_VIEW_DISTANCE_BLOCKS) {
            return NearbyMapType.GENERAL_SMALL;
        }
        if (safeRadius <= NearbyPlayers.GENERAL_AREA_VIEW_DISTANCE_BLOCKS) {
            return NearbyMapType.GENERAL;
        }
        return null;
    }
}
