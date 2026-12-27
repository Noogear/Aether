package com.aether.sky.app.permission;

import com.aether.core.db.SqlSession;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.TriStateBitSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.NO_PARENT;

/** Maps stable permission IDs to compiled flags and their domains. */
public final class FlagRegistry {
    private FlagRegistry() {}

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

    public static void persistIds(SkySchema t, SqlSession s, IslandPermissions.LiveState state) {
        var added = state.flags().entrySet().stream()
                .filter(entry -> entry.getValue().id() >= state.firstNewId()).toList();
        if (added.isEmpty()) return;
        s.batch("INSERT INTO " + t.permissions + "(kind,key_str,parent_key,id) VALUES(?,?,?,?)", added, (p, entry) -> {
            Flag flag = entry.getValue();
            p.setString(1, kind(flag.parentKey(), flag.domain())).setString(2, entry.getKey())
                    .setString(3, flag.parentKey()).setInt(4, flag.id());
        });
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

    static Map<String, Flag> buildFlags(
            Map<String, String> snapshot, Object2IntOpenHashMap<String> ids,
            Map<String, FlagDomain> domains, Set<String> memberFlags
    ) {
        Map<String, Flag> nextFlags = new LinkedHashMap<>(snapshot.size() * 2);
        for (var entry : snapshot.entrySet()) {
            String key = entry.getKey();
            String parent = entry.getValue();
            if (!parent.isEmpty() && !snapshot.containsKey(parent)) {
                throw new IllegalArgumentException("Missing parent " + parent);
            }
            FlagDomain domain = Objects.requireNonNull(domains.get(key), key);
            if (!parent.isEmpty() && (!snapshot.get(parent).isEmpty()
                    || domain == FlagDomain.ISLAND && domains.get(parent) != FlagDomain.ISLAND)) {
                throw new IllegalArgumentException("Invalid permission parent: " + key + " -> " + parent);
            }
            nextFlags.put(key, new Flag(key, ids.getInt(key),
                    parent.isEmpty() ? NO_PARENT : ids.getInt(parent), parent,
                    "environment".equals(parent), memberFlags.contains(key), domain));
        }
        return Collections.unmodifiableMap(nextFlags);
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
