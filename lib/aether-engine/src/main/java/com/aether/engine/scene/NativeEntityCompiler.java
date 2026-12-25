package com.aether.engine.scene;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.runtime.AetherScheduler;
import com.mojang.serialization.JavaOps;
import io.netty.util.concurrent.FastThreadLocalThread;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.syncher.SynchedEntityData.DataValue;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Cold-path offline MC 26.3 prototype entity compiler.
 * Materializes a detached {@link Entity} ({@code generation = true}), loads pure vanilla NBT via
 * {@link Entity#load(ValueInput)}, applies strongly typed Paper customizers, snapshots minimal
 * non-default {@link DataValue} diffs and dimensions, then discards the prototype.
 */
@TickThreadOnly
final class NativeEntityCompiler {

    private static final DataValue<?>[] EMPTY = new DataValue<?>[0];
    private static final Comparator<DataValue<?>> BY_ID = Comparator.comparingInt(DataValue::id);

    private NativeEntityCompiler() {}

    static EntityStatePatch compile(
            @Nullable World templateWorld, EntityType entityType, Map<String, Object> nbt,
            @Nullable Consumer<org.bukkit.entity.Entity> customizer, @Nullable Consumer<String> warningSink
    ) {
        Level level = resolveSafeLevel(templateWorld);
        return compileOnLevel(level, entityType, nbt, customizer, warningSink);
    }

    static EntityStatePatch compileOverlay(
            @Nullable World templateWorld, EntityType entityType,
            Map<String, Object> baseNbt, Map<String, Object> overlayNbt,
            @Nullable Consumer<org.bukkit.entity.Entity> baseCustomizer,
            @Nullable Consumer<org.bukkit.entity.Entity> overlayCustomizer,
            @Nullable Consumer<String> warningSink
    ) {
        Level level = resolveSafeLevel(templateWorld);
        return compileOverlayOnLevel(
                level, entityType, baseNbt, overlayNbt, baseCustomizer, overlayCustomizer, warningSink
        );
    }

    private static Level resolveSafeLevel(@Nullable World templateWorld) {
        ensureNotEventLoopOrShardThread();
        Level level = resolveTemplateLevel(templateWorld);
        ensureServerLevelAccessSafe(level);
        return level;
    }

    private static EntityStatePatch compileOnLevel(
            Level level, EntityType entityType, Map<String, Object> nbt,
            @Nullable Consumer<org.bukkit.entity.Entity> customizer, @Nullable Consumer<String> warningSink
    ) {
        Entity prototype = instantiatePrototype(entityType, level);
        return compileAgainstPrototype(entityType, prototype, level, nbt, customizer, warningSink);
    }

    private static EntityStatePatch compileOverlayOnLevel(
            Level level, EntityType entityType,
            Map<String, Object> baseNbt, Map<String, Object> overlayNbt,
            @Nullable Consumer<org.bukkit.entity.Entity> baseCustomizer,
            @Nullable Consumer<org.bukkit.entity.Entity> overlayCustomizer,
            @Nullable Consumer<String> warningSink
    ) {
        Entity baseEntity = instantiatePrototype(entityType, level);
        DataValue<?>[] defaults = snapshotSorted(baseEntity);
        DataValue<?>[] baseSnap = applyAndSnapshot(baseEntity, level, baseNbt, baseCustomizer, null, warningSink);

        Entity overlayEntity = instantiatePrototype(entityType, level);
        Map<String, Object> merged = new LinkedHashMap<>(baseNbt.size() + overlayNbt.size());
        merged.putAll(baseNbt);
        merged.putAll(overlayNbt);
        DataValue<?>[] overlaySnap = applyAndSnapshot(
                overlayEntity, level, merged, baseCustomizer, overlayCustomizer, warningSink
        );

        DataValue<?>[] diff = diffValues(baseSnap, overlaySnap);
        return EntityStatePatch.ofRaw(
                entityType, diff, defaults,
                overlayEntity.getBbWidth(), overlayEntity.getBbHeight(), overlayEntity.getEyeHeight()
        );
    }

    static CompletableFuture<List<EntityStatePatch>> compileBatchAsync(
            AetherScheduler scheduler, @Nullable World templateWorld, List<EntityStatePatch.CompileRequest> requests
    ) {
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(requests, "requests");
        if (requests.isEmpty()) return CompletableFuture.completedFuture(List.of());
        List<EntityStatePatch.CompileRequest> snapshot = List.copyOf(requests);
        MinecraftServer server = MinecraftServer.getServer();
        if (TickThread.isTickThread() || (server != null && server.getRunningThread() == Thread.currentThread())) {
            return CompletableFuture.completedFuture(compileBatchSync(templateWorld, snapshot));
        }
        CompletableFuture<List<EntityStatePatch>> future = new CompletableFuture<>();
        // A fresh virtual prototype lives at the origin until configured. Folia checks its region on Bukkit access.
        World world = templateWorld != null ? templateWorld : ((ServerLevel) resolveTemplateLevel(null)).getWorld();
        scheduler.runAtChunk(world, 0, 0, () -> {
            try {
                future.complete(compileBatchSync(world, snapshot));
            } catch (Throwable failure) {
                future.completeExceptionally(failure);
                if (failure instanceof Error err) throw err;
            }
        });
        return future;
    }

    private static List<EntityStatePatch> compileBatchSync(
            @Nullable World templateWorld, List<EntityStatePatch.CompileRequest> requests
    ) {
        Level level = resolveSafeLevel(templateWorld);
        List<EntityStatePatch> results = new ArrayList<>(requests.size());
        for (int i = 0, n = requests.size(); i < n; i++) {
            EntityStatePatch.CompileRequest req = requests.get(i);
            if (req.overlayNbt() != null || req.overlayCustomizer() != null) {
                results.add(compileOverlayOnLevel(
                        level, req.entityType(), req.nbt(),
                        req.overlayNbt() != null ? req.overlayNbt() : Map.of(),
                        req.customizer(), req.overlayCustomizer(), req.warningSink()
                ));
            } else {
                results.add(compileOnLevel(
                        level, req.entityType(), req.nbt(), req.customizer(), req.warningSink()
                ));
            }
        }
        return List.copyOf(results);
    }

    static EntityStatePatch compileAgainstPrototype(
            EntityType entityType, Entity prototype, Level level, Map<String, Object> nbt,
            @Nullable Consumer<org.bukkit.entity.Entity> customizer, @Nullable Consumer<String> warningSink
    ) {
        DataValue<?>[] defaults = snapshotSorted(prototype);
        DataValue<?>[] after = applyAndSnapshot(prototype, level, nbt, customizer, null, warningSink);
        DataValue<?>[] nonDefaults = diffValues(defaults, after);
        return EntityStatePatch.ofRaw(
                entityType, nonDefaults, defaults,
                prototype.getBbWidth(), prototype.getBbHeight(), prototype.getEyeHeight()
        );
    }

    static CompoundTag toCompoundTag(Map<String, Object> nbt) {
        Tag tag = JavaOps.INSTANCE.convertTo(NbtOps.INSTANCE, nbt);
        if (!(tag instanceof CompoundTag compound)) {
            throw new IllegalArgumentException("Entity properties must convert to an NBT compound");
        }
        return compound;
    }

    static DataValue<?>[] diffValues(DataValue<?>[] baseline, DataValue<?>[] target) {
        List<DataValue<?>> out = new ArrayList<>(Math.min(8, target.length));
        int i = 0;
        int j = 0;
        while (j < target.length) {
            DataValue<?> next = target[j];
            while (i < baseline.length && baseline[i].id() < next.id()) i++;
            if (i < baseline.length && baseline[i].id() == next.id()) {
                if (!Objects.equals(baseline[i].value(), next.value())) out.add(next);
                i++;
            } else {
                out.add(next);
            }
            j++;
        }
        return out.isEmpty() ? EMPTY : out.toArray(DataValue<?>[]::new);
    }

    static DataValue<?>[] sortById(@Nullable List<DataValue<?>> values) {
        if (values == null || values.isEmpty()) return EMPTY;
        DataValue<?>[] arr = values.toArray(DataValue<?>[]::new);
        Arrays.sort(arr, BY_ID);
        return arr;
    }

    private static DataValue<?>[] snapshotSorted(Entity entity) {
        return sortById(entity.getEntityData().packAll());
    }

    private static DataValue<?>[] applyAndSnapshot(
            Entity entity, Level level, Map<String, Object> nbt,
            @Nullable Consumer<org.bukkit.entity.Entity> firstCustomizer,
            @Nullable Consumer<org.bukkit.entity.Entity> secondCustomizer,
            @Nullable Consumer<String> warningSink
    ) {
        if (!nbt.isEmpty()) applyNbtProperties(entity, level, nbt, warningSink);
        if (firstCustomizer != null) firstCustomizer.accept(entity.getBukkitEntity());
        if (secondCustomizer != null) secondCustomizer.accept(entity.getBukkitEntity());
        return snapshotSorted(entity);
    }

    private static void applyNbtProperties(
            Entity entity, Level level, Map<String, Object> nbt, @Nullable Consumer<String> warningSink
    ) {
        CompoundTag compound = toCompoundTag(nbt);
        ProblemReporter.Collector collector = warningSink != null ? new ProblemReporter.Collector() : null;
        ProblemReporter reporter = collector != null ? collector : ProblemReporter.DISCARDING;
        ValueInput input = TagValueInput.create(reporter, level.registryAccess(), compound);
        entity.load(input);
        if (collector != null && !collector.isEmpty()) {
            collector.forEach((path, problem) -> warningSink.accept(path + ": " + problem.description()));
        }
    }

    private static Entity instantiatePrototype(EntityType entityType, Level level) {
        net.minecraft.world.entity.EntityType<?> nmsType = EngineInternals.nmsEntityType(entityType);
        if (nmsType == null) {
            throw new IllegalArgumentException("Unsupported entity type for offline compilation: " + entityType);
        }
        Entity created = nmsType.create(level, EntitySpawnReason.COMMAND);
        if (created == null) {
            throw new IllegalArgumentException("EntityType " + entityType + " cannot be instantiated as a virtual entity");
        }
        created.generation = true;
        return created;
    }

    static void ensureNotEventLoopOrShardThread() {
        if (Thread.currentThread() instanceof FastThreadLocalThread) {
            throw new IllegalStateException(
                    "EntityStatePatch compilation is a cold-path operation and must not run on Netty or engine shard threads"
            );
        }
    }

    static void ensureServerLevelAccessSafe(Level level) {
        if (!(level instanceof ServerLevel)) return;
        if (TickThread.isTickThread()) return;
        MinecraftServer server = MinecraftServer.getServer();
        if (server != null && server.getRunningThread() == Thread.currentThread()) return;
        throw new IllegalStateException(
                "EntityStatePatch compilation touches ServerLevel and must run on a tick or server startup thread"
        );
    }

    private static Level resolveTemplateLevel(@Nullable World templateWorld) {
        if (templateWorld instanceof CraftWorld craft) return craft.getHandle();
        MinecraftServer server = MinecraftServer.getServer();
        if (server != null) {
            ServerLevel overworld = server.overworld();
            if (overworld != null) return overworld;
        }
        throw new IllegalStateException("EntityStatePatch compilation requires a live World or running MinecraftServer");
    }
}
