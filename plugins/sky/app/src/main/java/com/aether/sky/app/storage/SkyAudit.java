package com.aether.sky.app.storage;

import java.util.Map;
import com.aether.core.db.SqlParams;
import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.api.AuditLogService;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.app.island.IslandData;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Core mutations write in their island transaction. Independent addon events share an ordered batcher. */
public final class SkyAudit implements AuditLogService, AutoCloseable {
    private final SkySchema schema;
    private final WriteBehindBatcher<Entry> queue;

    public SkyAudit(SkySchema schema, BackgroundIoExecutor io, Consumer<Throwable> errors) {
        this.schema = schema;
        queue = new WriteBehindBatcher<>(io, 128, 32,
                entries -> schema.db.writeTransactionVoid(s -> s.batch(insert(schema), entries, SkyAudit::bind)), errors);
    }

    @Override
    public void recordCustom(UUID island, @Nullable UUID actor, @Nullable UUID target, Key action, String detail) {
        String key = action.asString();
        if (key.length() > 64 || detail.length() > 1024 || detail.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Invalid audit action or detail");
        }
        queue.enqueue(new Entry(Objects.requireNonNull(island), actor, target, key, detail, System.currentTimeMillis()));
    }

    public void flushIfPending() { queue.flushIfPending(); }
    public int pending() { return queue.pendingEstimate(); }
    public CompletableFuture<Integer> flushAsync() { return queue.flushAsync(); }
    @Override public void close() { queue.close(); }

    @Override public CompletableFuture<List<Entry>> recent(UUID player, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Audit limit out of bounds");
        String id = player.toString();
        return flushAsync().thenCompose(ignored -> schema.db.readAsync(s -> s.queryList(
                "SELECT island_id,actor_uuid,target_uuid,action,detail,created_at FROM " + schema.audit
                        + " WHERE actor_uuid=? OR target_uuid=? ORDER BY created_at DESC,id DESC LIMIT ?",
                p -> p.setString(1, id).setString(2, id).setInt(3, limit),
                r -> new Entry(UUID.fromString(r.getString(1)), uuid(r.nullableString(2)), uuid(r.nullableString(3)),
                        r.getString(4), r.getString(5), r.getLong(6)))));
    }

    private static @Nullable UUID uuid(@Nullable String id) { return id == null ? null : UUID.fromString(id); }

    private static String insert(SkySchema schema) {
        return "INSERT INTO " + schema.audit + "(id,island_id,actor_uuid,target_uuid,action,detail,created_at) VALUES(?,?,?,?,?,?,?)";
    }

    private static void bind(SqlParams params, Entry e) {
        params.setString(1, UUID.randomUUID().toString()).setString(2, e.island().toString())
                .setString(3, Objects.toString(e.actor(), null)).setString(4, Objects.toString(e.target(), null))
                .setString(5, e.action()).setString(6, e.detail()).setLong(7, e.timestamp());
    }

    public static void write(SqlSession s, SkySchema schema, UUID island, @Nullable UUID actor, AuditAction action, String detail) {
        var entry = new Entry(island, actor, null, action, detail, System.currentTimeMillis());
        s.update(insert(schema), p -> bind(p, entry));
    }

    public static void change(SqlSession s, SkySchema schema, IslandData old, IslandData next, @Nullable UUID actor, Kind kind) {
        if (kind == Kind.TEAM) {
            var entries = team(old, next, actor);
            if (!entries.isEmpty()) {
                s.batch(insert(schema), entries, SkyAudit::bind);
                return;
            }
        }
        AuditAction action = classify(old, next, kind);
        UUID target = switch (action) {
            case TRANSFER, CREATE, DELETE, RESET, RESTORE -> next.owner();
            case PERMISSION -> changedMember(old, next);
            default -> null;
        };
        var entry = new Entry(next.id(), actor, target, action, next.view().name(), System.currentTimeMillis());
        s.update(insert(schema), p -> bind(p, entry));
    }

    static AuditAction classify(IslandData old, IslandData data, Kind kind) {
        if (kind != Kind.SETTINGS) return AuditAction.valueOf(kind.name());
        if (!data.homes().equals(old.homes())) return AuditAction.HOMES;
        if (!data.description().equals(old.description())) return AuditAction.DESCRIPTION;
        if (!data.templates().equals(old.templates())) return AuditAction.TEMPLATE;
        if (data.area().maxSizeChunks() != old.area().maxSizeChunks()) return AuditAction.MAX_SIZE;
        if (!data.meta().equals(old.meta())) return AuditAction.METADATA;
        if (!old.members().equals(data.members())) return AuditAction.PERMISSION;
        return accessAction(old, data);
    }

    private static AuditAction accessAction(IslandData old, IslandData data) {
        for (var world : data.worlds().entrySet()) {
            var prev = old.world(world.getKey());
            var next = world.getValue();
            if (prev == null || prev.locked() != next.locked()) return next.locked() ? AuditAction.LOCK : AuditAction.OPEN;
            if (!prev.rules().equals(next.rules())) return AuditAction.RULE;
            if (!prev.sameContent(next)) return AuditAction.PERMISSION;
        }
        return AuditAction.SETTINGS;
    }

    private static @Nullable UUID changedMember(IslandData old, IslandData data) {
        UUID global = changedKey(old.members(), data.members());
        if (global != null) return global;
        for (var world : data.worlds().entrySet()) {
            var previous = old.world(world.getKey());
            if (previous == null) continue;
            UUID local = changedKey(previous.members(), world.getValue().members());
            if (local != null) return local;
        }
        return null;
    }

    private static @Nullable UUID changedKey(Map<UUID, ?> before, Map<UUID, ?> after) {
        for (var entry : after.entrySet()) {
            if (!entry.getValue().equals(before.get(entry.getKey()))) return entry.getKey();
        }
        for (UUID key : before.keySet()) if (!after.containsKey(key)) return key;
        return null;
    }

    private static List<Entry> team(IslandData old, IslandData next, @Nullable UUID actor) {
        var entries = new ArrayList<Entry>();
        long now = System.currentTimeMillis();
        next.members().forEach((id, member) -> {
            var previous = old.members().get(id);
            if (!member.equals(previous)) entries.add(new Entry(next.id(), actor, id,
                    previous == null ? AuditAction.JOIN : AuditAction.ASSIGN, member.template(), now));
        });
        for (UUID id : old.members().keySet()) {
            if (!next.members().containsKey(id)) entries.add(new Entry(next.id(), actor, id,
                    id.equals(actor) ? AuditAction.LEAVE : AuditAction.KICK, next.view().name(), now));
        }
        coops(entries, old, next, actor, now);
        for (UUID id : next.bans()) {
            if (!old.bans().contains(id)) entries.add(new Entry(next.id(), actor, id, AuditAction.BAN, next.view().name(), now));
        }
        for (UUID id : old.bans()) {
            if (!next.bans().contains(id)) entries.add(new Entry(next.id(), actor, id, AuditAction.UNBAN, next.view().name(), now));
        }
        return entries;
    }

    private static void coops(List<Entry> entries, IslandData old, IslandData next, @Nullable UUID actor, long now) {
        next.coops().forEach((id, grant) -> {
            var previous = old.coops().get(id);
            if (!grant.equals(previous)) entries.add(new Entry(next.id(), actor, id,
                    previous == null ? AuditAction.COOP_GRANT : AuditAction.COOP_UPDATE, grant.template(), now));
        });
        for (UUID id : old.coops().keySet()) {
            if (!next.coops().containsKey(id)) entries.add(new Entry(next.id(), actor, id, AuditAction.COOP_REVOKE, next.view().name(), now));
        }
    }
}
