package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Island audit stream. Callers must enforce admin access before displaying history. */
@ThreadSafe
public interface AuditLogService {
    /** Built-in transaction actions. Add-ons use namespaced keys in the same stream. */
    enum AuditAction {
        CREATE, RESET, DELETE, PURGE, RESTORE, RESIZE, RENAME, TRANSFER, TEAM, SETTINGS, GROWTH, BIOME, PORTAL,
        HOMES, DESCRIPTION, TEMPLATE, MAX_SIZE, METADATA, LOCK, OPEN, RULE, PERMISSION, QUARANTINE,
        JOIN, ASSIGN, LEAVE, KICK, BAN, UNBAN, COOP_GRANT, COOP_UPDATE, COOP_REVOKE
    }

    /** A committed action. Historical and system actions may have no actor or target. */
    record Entry(UUID island, @Nullable UUID actor, @Nullable UUID target, String action, String detail, long timestamp) {
        public Entry(UUID island, @Nullable UUID actor, @Nullable UUID target, AuditAction action, String detail, long timestamp) {
            this(island, actor, target, action.name(), detail, timestamp);
        }
    }

    /** Queue an extension action with a namespaced key of up to 64 characters and at most 1024 characters of detail. */
    void recordCustom(UUID island, @Nullable UUID actor, @Nullable UUID target, Key action, String detail);

    /** Flush pending actions and look up the latest 1 to 100 records involving this player. */
    CompletableFuture<List<Entry>> recent(UUID player, int limit);
}
