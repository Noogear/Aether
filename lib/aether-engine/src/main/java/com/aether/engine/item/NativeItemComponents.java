package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigDiagnostics.Severity;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.internal.EngineInternals;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JavaOps;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.key.Key;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.component.CustomData;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Package-private MC 26.3 NMS and DFU bridge compiling arbitrary YAML/Java data component maps into
 * immutable {@link DataComponentPatch} instances, merging {@code custom_data}, cloning static NMS
 * prototypes, and exporting components round-trip without leaking NMS types to public APIs.
 */
@ThreadSafe
final class NativeItemComponents {

    private static final String MISSING_REGISTRY_MARKER = "Can't access registry";

    record CompiledPatch(
            DataComponentPatch patch,
            @Nullable CompoundTag mergedCustomData,
            boolean fullRegistryBacked,
            boolean hasDeferredDynamic
    ) {
        static final CompiledPatch EMPTY = new CompiledPatch(DataComponentPatch.EMPTY, null, true, false);
        boolean isEmpty() { return patch.isEmpty() && mergedCustomData == null; }
    }

    private record ResolvedType(String canonicalKey, DataComponentType<?> type) {}

    private static final class CompileCtx {
        final RegistryOps<Object> ops;
        final DataComponentPatch.Builder builder = DataComponentPatch.builder();
        final boolean fullRegistries;
        final ConfigDiagnostics diagnostics;
        final YamlNode.@Nullable Mapping sourceMapping;
        @Nullable CompoundTag mergedCustom;
        boolean deferredDynamic;

        CompileCtx(RegistryOps<Object> ops, boolean fullRegistries,
                ConfigDiagnostics diagnostics, YamlNode.@Nullable Mapping sourceMapping) {
            this.ops = ops;
            this.fullRegistries = fullRegistries;
            this.diagnostics = diagnostics;
            this.sourceMapping = sourceMapping;
        }

        void mergeCustomTag(CompoundTag source) {
            if (source.isEmpty()) return;
            if (mergedCustom == null) mergedCustom = new CompoundTag();
            mergedCustom.merge(source);
        }
    }

    private NativeItemComponents() {}

    static boolean isRegistryReady() {
        return net.minecraft.SharedConstants.getCurrentVersion() != null && BuiltInRegistries.DATA_COMPONENT_TYPE.size() > 0;
    }
    static boolean hasFullServerRegistries() { return MinecraftServer.getServer() != null; }

    static @Nullable String resolveCanonicalKnownKey(String trimmedBody) {
        ResolvedType resolved = resolveTrimmed(trimmedBody);
        return resolved != null ? resolved.canonicalKey() : null;
    }

    private static @Nullable DataComponentType<?> resolveTrimmedType(String trimmed) {
        ResolvedType resolved = resolveTrimmed(trimmed);
        return resolved != null ? resolved.type() : null;
    }

    private static @Nullable ResolvedType resolveTrimmed(String trimmed) {
        if (!isRegistryReady() || trimmed.isEmpty()) return null;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        int colon = lower.indexOf(':');
        String ns = colon > 0 ? lower.substring(0, colon) : "minecraft";
        String rawPath = colon > 0 ? lower.substring(colon + 1) : lower;
        String snakePath = rawPath.replace('-', '_');
        if (Key.parseableNamespace(ns) && Key.parseableValue(snakePath)) {
            Key key = Key.key(ns, snakePath);
            DataComponentType<?> direct = BuiltInRegistries.DATA_COMPONENT_TYPE.getValue(PaperAdventure.asVanilla(key));
            if (direct != null && direct.codec() != null) return new ResolvedType(key.asString(), direct);
        }
        return resolveComponentAdaptive(ns, rawPath);
    }

    private static @Nullable DataComponentType<?> resolveCanonicalComponentType(String canonicalKey) {
        int colon = canonicalKey.indexOf(':');
        if (colon > 0) {
            String ns = canonicalKey.substring(0, colon);
            String path = canonicalKey.substring(colon + 1);
            if (Key.parseableNamespace(ns) && Key.parseableValue(path)) {
                DataComponentType<?> direct = BuiltInRegistries.DATA_COMPONENT_TYPE.getValue(
                        PaperAdventure.asVanilla(Key.key(ns, path)));
                if (direct != null && direct.codec() != null) return direct;
            }
            ResolvedType adaptive = resolveComponentAdaptive(ns, path);
            return adaptive != null ? adaptive.type() : null;
        }
        ResolvedType resolved = resolveTrimmed(canonicalKey);
        return resolved != null ? resolved.type() : null;
    }

    private static @Nullable ResolvedType resolveComponentAdaptive(String ns, String rawPath) {
        String normPath = YamlCodec.normalizeKey(rawPath);
        for (var id : BuiltInRegistries.DATA_COMPONENT_TYPE.keySet()) {
            if (id.getNamespace().equals(ns) && YamlCodec.normalizeKey(id.getPath()).equals(normPath)) {
                DataComponentType<?> type = BuiltInRegistries.DATA_COMPONENT_TYPE.getValue(id);
                if (type != null && type.codec() != null) return new ResolvedType(id.toString(), type);
            }
        }
        return null;
    }

    static CompiledPatch compilePatch(
            Map<String, Object> rawComponents, List<String> removeKeys,
            ConfigDiagnostics diagnostics, YamlNode.@Nullable Mapping sourceMapping,
            @Nullable Map<String, String> diagnosticPaths
    ) {
        return compilePatchCore(rawComponents, removeKeys, diagnostics, sourceMapping, diagnosticPaths, false);
    }

    static CompiledPatch compilePatchTrusted(
            Map<String, Object> canonicalComponents, List<String> canonicalRemoveKeys,
            ConfigDiagnostics diagnostics, YamlNode.@Nullable Mapping sourceMapping,
            Map<String, String> diagnosticPaths
    ) {
        return compilePatchCore(canonicalComponents, canonicalRemoveKeys, diagnostics, sourceMapping, diagnosticPaths, true);
    }

    private static CompiledPatch compilePatchCore(
            Map<String, Object> components, List<String> removeKeys,
            ConfigDiagnostics diagnostics, YamlNode.@Nullable Mapping sourceMapping,
            @Nullable Map<String, String> diagnosticPaths, boolean trustedCanonical
    ) {
        if (components.isEmpty() && removeKeys.isEmpty()) return CompiledPatch.EMPTY;
        if (!isRegistryReady()) return new CompiledPatch(DataComponentPatch.EMPTY, null, false, true);
        boolean fullRegistries = hasFullServerRegistries();
        CompileCtx ctx = new CompileCtx(activeOps(), fullRegistries, diagnostics, sourceMapping);
        applyRemovals(ctx, removeKeys, trustedCanonical);
        for (var entry : components.entrySet()) {
            String key = entry.getKey();
            String diagPath = diagnosticPaths != null ? diagnosticPaths.getOrDefault(key, key) : key;
            compileEntry(ctx, key, entry.getValue(), diagPath, trustedCanonical);
        }
        return new CompiledPatch(ctx.builder.build(), ctx.mergedCustom, fullRegistries, ctx.deferredDynamic);
    }

    static void applyCompiledPatchNms(net.minecraft.world.item.ItemStack nms, CompiledPatch compiled) {
        if (!compiled.isEmpty()) applyNonEmptyPatchNms(nms, compiled);
    }

    static ItemStack applyNonEmptyPatch(ItemStack bukkitStack, CompiledPatch compiled) {
        ItemStack craft = EngineInternals.ensureCraftStack(bukkitStack);
        applyNonEmptyPatchNms(CraftItemStack.unwrap(craft), compiled);
        return craft;
    }

    private static void applyNonEmptyPatchNms(net.minecraft.world.item.ItemStack nms, CompiledPatch compiled) {
        if (!compiled.patch().isEmpty()) nms.applyComponents(compiled.patch());
        CompoundTag custom = compiled.mergedCustomData();
        if (custom != null) {
            CustomData.update(DataComponents.CUSTOM_DATA, nms, tag -> tag.merge(custom));
        }
    }

    static boolean isPlainVanillaItem(ItemStack stack) {
        return EngineInternals.unwrapNmsItem(stack).getComponentsPatch().isEmpty();
    }

    static net.minecraft.world.item.ItemStack snapshotNmsPrototype(ItemStack bukkitStack) {
        return EngineInternals.unwrapNmsItem(bukkitStack).copyWithCount(1);
    }

    static ItemStack copyFromNmsPrototype(net.minecraft.world.item.ItemStack prototype, int amount) {
        return CraftItemStack.asBukkitMirror(prototype.copyWithCount(amount));
    }

    static Map<String, Object> exportComponents(ItemStack stack) {
        return (stack.isEmpty() || !isRegistryReady()) ? Map.of() : exportComponentsNms(EngineInternals.unwrapNmsItem(stack));
    }

    static Map<String, Object> exportComponentsNms(net.minecraft.world.item.ItemStack nms) {
        return (nms.isEmpty() || !isRegistryReady()) ? Map.of() : exportPatch(nms.getComponentsPatch());
    }

    static Map<String, Object> exportPatch(DataComponentPatch patch) {
        if (patch.isEmpty() || !isRegistryReady()) return Map.of();
        DataResult<Object> encoded = DataComponentPatch.CODEC.encodeStart(activeOps(), patch);
        if (encoded.isError()) {
            String err = encoded.error().map(DataResult.Error::message).orElse("unknown codec error");
            throw new IllegalStateException("Failed to encode item data components: " + err);
        }
        return (encoded.getOrThrow() instanceof Map<?, ?> map && !map.isEmpty()) ? freezeMap(map) : Map.of();
    }

    private static void applyRemovals(CompileCtx ctx, List<String> removeKeys, boolean trustedCanonical) {
        for (int i = 0, n = removeKeys.size(); i < n; i++) {
            String key = removeKeys.get(i);
            DataComponentType<?> type = trustedCanonical
                    ? resolveCanonicalComponentType(key) : resolveTrimmedType(key.strip());
            if (type != null) ctx.builder.remove(type);
            else report(ctx, Severity.WARNING, "remove-components",
                    "Unknown or non-persistent data component to remove: '" + key + "'");
        }
    }

    private static void compileEntry(
            CompileCtx ctx, String rawKey, Object rawVal, String diagPath, boolean trustedCanonical
    ) {
        String key = trustedCanonical ? rawKey : rawKey.strip();
        if (key.startsWith("!")) {
            String body = key.substring(1);
            DataComponentType<?> removed = trustedCanonical
                    ? resolveCanonicalComponentType(body) : resolveTrimmedType(body.strip());
            if (removed != null) ctx.builder.remove(removed);
            else report(ctx, Severity.WARNING, diagPath,
                    "Unknown or non-persistent data component to remove: '" + rawKey + "'");
            return;
        }
        DataComponentType<?> type = trustedCanonical
                ? resolveCanonicalComponentType(key) : resolveTrimmedType(key);
        if (type == null) {
            report(ctx, Severity.ERROR, diagPath, "Unknown or non-persistent data component '" + rawKey + "'");
            return;
        }
        if (type == DataComponents.CUSTOM_DATA) decodeCustomData(ctx, rawKey, rawVal, diagPath);
        else decodeTyped(ctx, type, rawKey, rawVal, diagPath);
    }

    @SuppressWarnings("deprecation") // getUnsafe() is read-only before merging into our private CompoundTag
    private static void decodeCustomData(CompileCtx ctx, String rawKey, Object rawVal, String diagPath) {
        DataResult<CustomData> result = DataComponents.CUSTOM_DATA.codecOrThrow().parse(ctx.ops, rawVal);
        if (result.isSuccess()) {
            ctx.mergeCustomTag(result.getOrThrow().getUnsafe());
            return;
        }
        handleDecodeError(ctx, rawKey, diagPath, result.error().map(DataResult.Error::message).orElse("invalid custom_data"));
    }

    private static <T> void decodeTyped(
            CompileCtx ctx, DataComponentType<T> type, String rawKey, Object rawVal, String diagPath
    ) {
        Codec<T> codec = type.codecOrThrow();
        if (rawVal instanceof Boolean bool) {
            decodeBooleanOrUnit(ctx, type, codec, rawKey, bool, diagPath);
            return;
        }
        DataResult<T> result = parseWithCaseFallback(codec, ctx.ops, rawVal);
        if (result.isSuccess()) {
            ctx.builder.set(type, result.getOrThrow());
            return;
        }
        handleDecodeError(ctx, rawKey, diagPath, result.error().map(DataResult.Error::message).orElse("invalid component"));
    }

    private static <T> void decodeBooleanOrUnit(
            CompileCtx ctx, DataComponentType<T> type, Codec<T> codec,
            String rawKey, boolean value, String diagPath
    ) {
        DataResult<T> direct = codec.parse(ctx.ops, value);
        if (direct.isSuccess()) {
            ctx.builder.set(type, direct.getOrThrow());
            return;
        }
        DataResult<T> unit = codec.parse(ctx.ops, Map.of());
        if (unit.isSuccess()) {
            if (value) ctx.builder.set(type, unit.getOrThrow());
            return;
        }
        handleDecodeError(ctx, rawKey, diagPath, direct.error().map(DataResult.Error::message).orElse("invalid boolean"));
    }

    private static <T> DataResult<T> parseWithCaseFallback(Codec<T> codec, RegistryOps<Object> ops, Object rawVal) {
        DataResult<T> first = codec.parse(ops, rawVal);
        if (first.isSuccess() || !(rawVal instanceof String str)) return first;
        String lower = str.toLowerCase(Locale.ROOT);
        if (lower.equals(str)) return first;
        DataResult<T> lowered = codec.parse(ops, lower);
        return lowered.isSuccess() ? lowered : first;
    }

    private static void handleDecodeError(CompileCtx ctx, String rawKey, String diagPath, String errorMessage) {
        if (!ctx.fullRegistries && errorMessage.contains(MISSING_REGISTRY_MARKER)) {
            ctx.deferredDynamic = true;
            return;
        }
        report(ctx, Severity.ERROR, diagPath, "Invalid data component '" + rawKey + "': " + errorMessage);
    }

    private static void report(CompileCtx ctx, Severity severity, String diagPath, String msg) {
        if (ctx.sourceMapping != null) {
            ctx.diagnostics.add(severity, ctx.sourceMapping.spanOf(diagPath), ctx.sourceMapping.fullPath(diagPath), msg);
        } else {
            ctx.diagnostics.add(severity, null, diagPath, msg);
        }
    }

    private static RegistryOps<Object> activeOps() {
        MinecraftServer server = MinecraftServer.getServer();
        RegistryAccess registries = server != null
                ? server.registryAccess()
                : RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        return RegistryOps.create(JavaOps.INSTANCE, registries);
    }

    private static Map<String, Object> freezeMap(Map<?, ?> source) {
        Map<String, Object> out = new LinkedHashMap<>(source.size());
        for (var entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                out.put(entry.getKey().toString(), freezeValue(entry.getValue()));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static Object freezeValue(Object value) {
        if (value instanceof Map<?, ?> map) return freezeMap(map);
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (int i = 0, n = list.size(); i < n; i++) {
                Object elem = list.get(i);
                if (elem != null) out.add(freezeValue(elem));
            }
            return Collections.unmodifiableList(out);
        }
        return value;
    }
}
