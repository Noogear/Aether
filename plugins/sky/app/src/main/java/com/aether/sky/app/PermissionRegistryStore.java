package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.sky.app.IslandPermissions.Flag;
import com.aether.sky.app.IslandPermissions.LiveState;
import com.aether.sky.app.IslandPermissions.PolicySnapshot;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.PermissionPolicyConfig.CustomFlagSpec;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.TriStateBitSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.NO_PARENT;

/** Synchronizes stable permission IDs and hosts the in-memory world role-template cache. */
final class PermissionRegistryStore {
    private static final Logger LOG = LoggerFactory.getLogger(PermissionRegistryStore.class);

    private final AtomicBoolean templatesLoaded = new AtomicBoolean();
    private final Map<String, TriStateBitSet> templates = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> names = new ConcurrentHashMap<>();

    LiveState buildLiveState(
            PermissionPolicyConfig config, SkySchema t, SqlSession s,
            Map<String, String> snapshot, Map<String, FlagDomain> domains,
            Set<String> memberFlags, Set<String> memberDefaults
    ) {
        Map<String, Map<String, String>> labels = new HashMap<>();
        for (CustomFlagSpec spec : config.customFlags().values()) {
            String existing = snapshot.putIfAbsent(spec.key(), spec.parent());
            if (existing != null && !existing.equals(spec.parent())) {
                throw new IllegalArgumentException(
                        "Custom permission '" + spec.key() + "' conflicts with parent '" + existing + "'");
            }
            domains.put(spec.key(), spec.membersOnly() ? FlagDomain.ISLAND : spec.domain());
            if (spec.membersOnly()) memberFlags.add(spec.key());
            if (spec.memberDefault()) memberDefaults.add(spec.key());
            if (!spec.labels().isEmpty()) labels.put(spec.key(), spec.labels());
        }
        var ids = syncIds(t, s, snapshot);
        Map<String, Flag> built = Collections.unmodifiableMap(buildFlags(snapshot, ids, domains, memberFlags));
        @Nullable Flag[] byId = buildById(built);
        List<String> keys = List.copyOf(snapshot.keySet());
        CompiledWorldPolicy global = CompiledWorldPolicy.compile(
                config.global(), built::containsKey, k -> built.get(k).id(), memberDefaults);
        Map<String, CompiledWorldPolicy> byWorld = new LinkedHashMap<>();
        config.worlds().forEach((name, spec) -> byWorld.put(name,
                CompiledWorldPolicy.compile(spec, built::containsKey, k -> built.get(k).id(), memberDefaults)));
        return new LiveState(config, built, byId, keys, new PolicySnapshot(global, Map.copyOf(byWorld)), Map.copyOf(labels));
    }

    Object2IntOpenHashMap<String> syncIds(SkySchema t, SqlSession s, Map<String, String> snapshot) {
        var ids = new Object2IntOpenHashMap<String>();
        s.forEachRow("SELECT key_str,id,parent_key FROM " + t.permissions, SqlSession.ParamBinder.NONE, row -> {
            String key = row.getString(1);
            String parent = snapshot.get(key);
            if (parent != null && !parent.equals(row.getString(3))) {
                throw new IllegalStateException("Permission parent changed: " + key);
            }
            ids.put(key, row.getInt(2));
        });
        insertMissing(t, s, snapshot, ids);
        return ids;
    }

    private static void insertMissing(
            SkySchema t, SqlSession s, Map<String, String> snapshot, Object2IntOpenHashMap<String> ids
    ) {
        int next = 0;
        for (int id : ids.values()) {
            if (id >= next) next = id + 1;
        }
        for (var entry : snapshot.entrySet()) {
            String key = entry.getKey();
            if (ids.containsKey(key)) continue;
            if (next > 65535) throw new IllegalStateException("Permission registry full");
            int id = next++;
            String parent = entry.getValue();
            String kind = "environment".equals(parent) ? "rule" : "permission";
            s.update("INSERT INTO " + t.permissions + "(kind,key_str,parent_key,id) VALUES(?,?,?,?)",
                    p -> p.setString(1, kind).setString(2, key).setString(3, parent).setInt(4, id));
            ids.put(key, id);
        }
    }

    Map<String, Flag> buildFlags(
            Map<String, String> snapshot, Object2IntOpenHashMap<String> ids,
            Map<String, FlagDomain> domains, Set<String> memberFlags
    ) {
        Map<String, Flag> nextFlags = new HashMap<>(snapshot.size() * 2);
        for (var entry : snapshot.entrySet()) {
            String key = entry.getKey();
            String parent = entry.getValue();
            if (!parent.isEmpty() && !snapshot.containsKey(parent)) {
                throw new IllegalArgumentException("Missing parent " + parent);
            }
            FlagDomain domain = domains.getOrDefault(key, FlagDomain.WORLD);
            nextFlags.put(key, new Flag(ids.getInt(key),
                    parent.isEmpty() ? NO_PARENT : ids.getInt(parent), parent,
                    "environment".equals(parent), memberFlags.contains(key), domain));
        }
        return nextFlags;
    }

    static @Nullable Flag[] buildById(Map<String, Flag> flags) {
        int maxId = -1;
        for (Flag flag : flags.values()) {
            if (flag.id() > maxId) maxId = flag.id();
        }
        @Nullable Flag[] table = new Flag[maxId + 1];
        for (Flag flag : flags.values()) table[flag.id()] = flag;
        return table;
    }

    void loadTemplatesOnce(SkySchema t, SqlSession s) {
        if (templatesLoaded.compareAndSet(false, true)) {
            s.forEachRow("SELECT id,entries_bits FROM " + t.templates, SqlSession.ParamBinder.NONE,
                    r -> templateChanged(r.getString(1), TriStateBitSet.decode(Objects.requireNonNull(r.getBytes(2)))));
        }
    }

    boolean hasTemplate(String id) { return templates.containsKey(id); }

    TriStateBitSet template(@Nullable String name) {
        if (name == null) return EMPTY;
        TriStateBitSet value = templates.get(name);
        if (value == null) {
            LOG.warn("Missing permission template '{}', falling back to EMPTY", name);
            return EMPTY;
        }
        return value;
    }

    void templateChanged(String key, @Nullable TriStateBitSet value) {
        int split = key.indexOf('/');
        if (split < 1) return;
        String island = key.substring(0, split);
        if (value == null) {
            templates.remove(key);
            names.computeIfPresent(island, (k, set) -> {
                set.remove(key);
                return set.isEmpty() ? null : set;
            });
        } else {
            templates.put(key, value);
            names.computeIfAbsent(island, k -> new ConcurrentSkipListSet<>()).add(key);
        }
    }

    List<String> templates(UUID island) {
        Set<String> ids = names.get(island.toString());
        return ids == null ? List.of() : List.copyOf(ids);
    }

    /** Materializes a world-scoped role's local bits overlaid onto its linked template, filtered to WORLD domain. */
    TriStateBitSet materializeWorldRole(Map<String, Flag> flags, TriStateBitSet localBits, @Nullable String templateId) {
        TriStateBitSet base = templateId == null ? EMPTY : template(templateId);
        TriStateBitSet out = EMPTY;
        for (Flag flag : flags.values()) {
            if (flag.domain() != FlagDomain.WORLD || flag.rule() || "environment".equals(flag.parentKey())) continue;
            TriStateBitSet.Value local = localBits.value(flag.id());
            TriStateBitSet.Value chosen = local != TriStateBitSet.Value.INHERIT ? local : base.value(flag.id());
            if (chosen != TriStateBitSet.Value.INHERIT) out = out.with(flag.id(), chosen);
        }
        return out;
    }

    static TriStateBitSet filterDomain(Map<String, Flag> flags, TriStateBitSet bits, FlagDomain domain) {
        TriStateBitSet out = EMPTY;
        for (Flag flag : flags.values()) {
            if (flag.domain() != domain) continue;
            TriStateBitSet.Value v = bits.value(flag.id());
            if (v != TriStateBitSet.Value.INHERIT) out = out.with(flag.id(), v);
        }
        return out;
    }
}
