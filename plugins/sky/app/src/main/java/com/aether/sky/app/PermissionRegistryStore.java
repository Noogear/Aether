package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.sky.app.IslandPermissions.Flag;
import com.aether.sky.app.IslandPermissions.LiveState;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.TriStateBitSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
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

    static Object2IntOpenHashMap<String> readIds(
            SkySchema t, SqlSession s, Map<String, String> snapshot, Map<String, FlagDomain> domains
    ) {
        var ids = new Object2IntOpenHashMap<String>();
        s.forEachRow("SELECT key_str,id,parent_key,kind FROM " + t.permissions, SqlSession.ParamBinder.NONE, row -> {
            String key = row.getString(1);
            String parent = snapshot.get(key);
            if (parent != null && (!parent.equals(row.getString(3)) || !kind(parent, domains.get(key)).equals(row.getString(4)))) {
                throw new IllegalStateException("Permission parent or domain changed: " + key);
            }
            ids.put(key, row.getInt(2));
        });
        return ids;
    }

    private static String kind(String parent, FlagDomain domain) {
        return "environment".equals(parent) ? "rule" : domain.name();
    }

    static int assignIds(Map<String, String> snapshot, Object2IntOpenHashMap<String> ids) {
        int next = 0;
        for (int id : ids.values()) {
            if (id >= next) next = id + 1;
        }
        int first = next;
        for (String key : snapshot.keySet()) {
            if (ids.containsKey(key)) continue;
            if (next > 65535) throw new IllegalStateException("Permission registry full");
            ids.put(key, next++);
        }
        return first;
    }

    static void persistIds(SkySchema t, SqlSession s, LiveState candidate) {
        var added = candidate.flags().entrySet().stream()
                .filter(entry -> entry.getValue().id() >= candidate.firstNewId()).toList();
        if (added.isEmpty()) return;
        s.batch("INSERT INTO " + t.permissions + "(kind,key_str,parent_key,id) VALUES(?,?,?,?)", added, (p, entry) -> {
            Flag flag = entry.getValue();
            p.setString(1, kind(flag.parentKey(), flag.domain())).setString(2, entry.getKey())
                    .setString(3, flag.parentKey()).setInt(4, flag.id());
        });
    }

    static Map<String, Flag> buildFlags(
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
            if (!parent.isEmpty() && (!snapshot.get(parent).isEmpty()
                    || domain == FlagDomain.ISLAND && domains.get(parent) != FlagDomain.ISLAND)) {
                throw new IllegalArgumentException("Invalid permission parent: " + key + " -> " + parent);
            }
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
        return overlay(flags, localBits, template(templateId));
    }

    static TriStateBitSet overlay(Map<String, Flag> flags, TriStateBitSet localBits, TriStateBitSet base) {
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
