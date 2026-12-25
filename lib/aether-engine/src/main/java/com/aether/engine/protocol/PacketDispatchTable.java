package com.aether.engine.protocol;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe {@link ClassValue}-backed dispatch table supporting dynamic registration,
 * subclass matching, priority ordering, and empty-slot fast exits with zero steady-state allocation.
 */
@ThreadSafe
final class PacketDispatchTable {

    private record Rule(Class<?> packetType, PacketHook hook) {}

    private static final Comparator<PacketHook> PRIORITY_ORDER = Comparator.comparingInt(PacketHook::priority);

    private final List<Rule> rules = new ArrayList<>();
    private final AtomicInteger version = new AtomicInteger(1);
    private volatile List<Rule> snapshot = List.of();
    private final ClassValue<AtomicReference<PacketSlot>> slots = new ClassValue<>() {
        @Override
        protected AtomicReference<PacketSlot> computeValue(Class<?> type) {
            return new AtomicReference<>(buildSlot(type, version.get(), snapshot));
        }
    };

    synchronized void register(Class<?> packetType, PacketHook hook) {
        Objects.requireNonNull(packetType, "packetType");
        Objects.requireNonNull(hook, "hook");
        rules.add(new Rule(packetType, hook));
        publishLocked();
    }

    synchronized void unregister(PacketHook hook) {
        Objects.requireNonNull(hook, "hook");
        if (rules.removeIf(r -> r.hook() == hook)) {
            publishLocked();
        }
    }

    synchronized void clear() {
        if (rules.isEmpty()) {
            return;
        }
        rules.clear();
        publishLocked();
    }

    /** Returns all unique hooks registered for {@code OUTBOUND_TRANSFORM} bundle completion callbacks. */
    synchronized PacketHook[] bundleCompleters() {
        List<PacketHook> out = new ArrayList<>();
        for (Rule r : rules) {
            if (r.hook().phase() == PacketHook.Phase.OUTBOUND_TRANSFORM && !out.contains(r.hook())) {
                out.add(r.hook());
            }
        }
        out.sort(PRIORITY_ORDER);
        return out.toArray(new PacketHook[0]);
    }

    @HotPath
    PacketSlot slotFor(Class<?> packetType) {
        AtomicReference<PacketSlot> cell = slots.get(packetType);
        PacketSlot cached = cell.get();
        int currentVersion = version.get();
        if (cached.version() == currentVersion) {
            return cached;
        }
        PacketSlot rebuilt = buildSlot(packetType, currentVersion, snapshot);
        cell.set(rebuilt);
        return rebuilt;
    }

    private void publishLocked() {
        snapshot = List.copyOf(rules);
        version.incrementAndGet();
    }

    private static PacketSlot buildSlot(Class<?> type, int ver, List<Rule> activeRules) {
        boolean isBundle = ClientboundBundlePacket.class.isAssignableFrom(type);
        List<PacketHook> inbound = null;
        List<PacketHook> outTransform = null;
        List<PacketHook> outObserve = null;
        for (int i = 0, n = activeRules.size(); i < n; i++) {
            Rule rule = activeRules.get(i);
            if (!rule.packetType().isAssignableFrom(type)) {
                continue;
            }
            PacketHook hook = rule.hook();
            switch (hook.phase()) {
                case INBOUND -> inbound = addHook(inbound, hook);
                case OUTBOUND_TRANSFORM -> outTransform = addHook(outTransform, hook);
                case OUTBOUND_OBSERVE -> outObserve = addHook(outObserve, hook);
            }
        }
        if (!isBundle && inbound == null && outTransform == null && outObserve == null) {
            return new PacketSlot(ver, false, null, null, null);
        }
        return new PacketSlot(ver, isBundle, freeze(inbound), freeze(outTransform), freeze(outObserve));
    }

    private static List<PacketHook> addHook(@Nullable List<PacketHook> list, PacketHook hook) {
        List<PacketHook> target = list == null ? new ArrayList<>(2) : list;
        target.add(hook);
        return target;
    }

    private static PacketHook @Nullable [] freeze(@Nullable List<PacketHook> list) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        list.sort(PRIORITY_ORDER);
        return list.toArray(new PacketHook[0]);
    }
}
