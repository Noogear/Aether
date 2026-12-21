package com.aether.engine.scene;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.internal.EngineInternals;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Cold-path offline MC 26.3 prototype entity compiler.
 * Materializes a detached, never-added {@link Entity}, applies arbitrary vanilla NBT + shorthands
 * via Mojang's native {@link Entity#load(ValueInput)}, extracts minimal non-default
 * {@link DataValue} snapshots and entity dimensions, then discards the prototype entity.
 */
@TickThreadOnly
final class NativeEntityCompiler {

    private static final DataValue<?>[] EMPTY = new DataValue<?>[0];
    private static final Comparator<DataValue<?>> BY_ID = Comparator.comparingInt(DataValue::id);
    private static final Map<String, BiConsumer<Map<String, Object>, Object>> SHORTHANDS = Map.of(
            "baby", NativeEntityCompiler::applyBabyShorthand,
            "sitting", (out, val) -> out.put("Sitting", Boolean.TRUE.equals(val)),
            "silent", (out, val) -> out.put("Silent", Boolean.TRUE.equals(val)),
            "no-gravity", (out, val) -> out.put("NoGravity", Boolean.TRUE.equals(val)),
            "no_gravity", (out, val) -> out.put("NoGravity", Boolean.TRUE.equals(val)),
            "invulnerable", (out, val) -> out.put("Invulnerable", Boolean.TRUE.equals(val))
    );

    private NativeEntityCompiler() {}

    static EntityStatePatch compile(@Nullable World templateWorld, EntityType entityType, Map<String, Object> properties) {
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(properties, "properties");
        ensureNotEventLoopOrShardThread();
        Level level = resolveTemplateLevel(templateWorld);
        ensureServerLevelAccessSafe(level);
        Entity prototype = instantiatePrototype(entityType, level);
        return compileAgainstPrototype(entityType, prototype, level, properties);
    }

    static EntityStatePatch compileOverlay(
            @Nullable World templateWorld,
            EntityType entityType,
            Map<String, Object> baseProperties,
            Map<String, Object> overlayProperties
    ) {
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(baseProperties, "baseProperties");
        Objects.requireNonNull(overlayProperties, "overlayProperties");
        ensureNotEventLoopOrShardThread();
        Level level = resolveTemplateLevel(templateWorld);
        ensureServerLevelAccessSafe(level);
        Entity baseEntity = instantiatePrototype(entityType, level);
        DataValue<?>[] defaults = snapshotSorted(baseEntity);
        if (!baseProperties.isEmpty()) applyProperties(baseEntity, level, baseProperties);
        DataValue<?>[] baseSnap = snapshotSorted(baseEntity);

        Entity overlayEntity = instantiatePrototype(entityType, level);
        Map<String, Object> merged = new LinkedHashMap<>(baseProperties.size() + overlayProperties.size());
        merged.putAll(baseProperties);
        merged.putAll(overlayProperties);
        if (!merged.isEmpty()) applyProperties(overlayEntity, level, merged);
        DataValue<?>[] overlaySnap = snapshotSorted(overlayEntity);

        DataValue<?>[] diff = diffValues(baseSnap, overlaySnap);
        return EntityStatePatch.ofRaw(
                entityType, diff, defaults,
                overlayEntity.getBbWidth(), overlayEntity.getBbHeight(), overlayEntity.getEyeHeight()
        );
    }

    static EntityStatePatch compileAgainstPrototype(
            EntityType entityType, Entity prototype, Level level, Map<String, Object> properties
    ) {
        DataValue<?>[] defaults = snapshotSorted(prototype);
        if (!properties.isEmpty()) applyProperties(prototype, level, properties);
        DataValue<?>[] after = snapshotSorted(prototype);
        DataValue<?>[] nonDefaults = diffValues(defaults, after);
        return EntityStatePatch.ofRaw(
                entityType, nonDefaults, defaults,
                prototype.getBbWidth(), prototype.getBbHeight(), prototype.getEyeHeight()
        );
    }

    static CompoundTag toCompoundTag(Map<String, Object> rawProperties) {
        Map<String, Object> normalized = normalizeShorthands(rawProperties);
        Tag tag = JavaOps.INSTANCE.convertTo(NbtOps.INSTANCE, normalized);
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
        java.util.Arrays.sort(arr, BY_ID);
        return arr;
    }

    private static DataValue<?>[] snapshotSorted(Entity entity) {
        return sortById(entity.getEntityData().packAll());
    }

    private static void applyProperties(Entity entity, Level level, Map<String, Object> properties) {
        CompoundTag tag = toCompoundTag(properties);
        ValueInput input = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag);
        entity.load(input);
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

    private static Map<String, Object> normalizeShorthands(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw.size() + 2);
        for (var entry : raw.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (key == null || val == null) continue;
            applyShorthandOrPassthrough(out, key, val);
        }
        return out;
    }

    private static void applyShorthandOrPassthrough(Map<String, Object> out, String key, Object val) {
        BiConsumer<Map<String, Object>, Object> handler = SHORTHANDS.get(key.strip().toLowerCase(Locale.ROOT));
        if (handler != null) handler.accept(out, val);
        else out.put(key, val);
    }

    private static void applyBabyShorthand(Map<String, Object> out, Object val) {
        boolean baby = Boolean.TRUE.equals(val);
        out.putIfAbsent("IsBaby", baby);
        out.putIfAbsent("Age", baby ? -24_000 : 0);
    }
}
