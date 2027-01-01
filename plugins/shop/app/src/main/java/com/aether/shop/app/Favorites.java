package com.aether.shop.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** 收藏与结算相互独立。顺序在同一 SQLite 写事务内交换，重复添加保持原位置。 */
record Favorites(DatabasePool db) {
    record Pin(long id, String kind, String target) {}

    static SchemaMigration schema() {
        return new SchemaMigration(8, "Market discovery and bookmarks", List.of(
                "ALTER TABLE shop_orders ADD COLUMN keywords TEXT NOT NULL DEFAULT ''",
                """
                CREATE TABLE shop_favorites (
                  id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, kind TEXT NOT NULL,
                  target TEXT NOT NULL, position INTEGER NOT NULL, UNIQUE(owner,kind,target))
                """,
                "CREATE INDEX shop_saved_order ON shop_favorites(owner,position)",
                "CREATE INDEX shop_saved_kind ON shop_favorites(owner,kind,position)",
                "CREATE INDEX shop_box_history ON shop_box_trades(box,owner,state)",
                "CREATE TABLE shop_box_search (id TEXT PRIMARY KEY, keywords TEXT NOT NULL)",
                """
                CREATE TRIGGER shop_forget_box AFTER DELETE ON shop_favorites WHEN old.kind='box' BEGIN
                    DELETE FROM shop_box_search WHERE id=old.target AND NOT EXISTS(
                      SELECT 1 FROM shop_favorites WHERE kind='box' AND target=old.target);
                END
                """, "CREATE INDEX shop_saved_target ON shop_favorites(target,kind)"));
    }

    static SchemaMigration privateIndex() {
        return new SchemaMigration(9, "Owner scoped bookmark search", List.of(
                "ALTER TABLE shop_favorites ADD COLUMN keywords TEXT NOT NULL DEFAULT ''",
                """
                UPDATE shop_favorites SET keywords=COALESCE(
                  (SELECT keywords FROM shop_box_search WHERE id=target),'') WHERE kind='box'
                """,
                "DROP TRIGGER shop_forget_box",
                "DROP TABLE shop_box_search",
                "DROP INDEX shop_saved_target"));
    }

    CompletableFuture<Boolean> save(UUID player, String kind, String target, String keywords) {
        String owner = player.toString();
        return db.writeAsync(s -> s.update("""
                INSERT INTO shop_favorites(owner,kind,target,position,keywords)
                SELECT ?,?,?,coalesce(max(position),0)+1,? FROM shop_favorites WHERE owner=?
                ON CONFLICT(owner,kind,target) DO NOTHING
                """, p -> p.setString(1, owner).setString(2, kind).setString(3, target)
                .setString(4, keywords).setString(5, owner)) == 1);
    }

    private static String filter(boolean boxes, ShopSearch.Query query) {
        return " FROM shop_favorites WHERE owner=?" + (boxes ? " AND kind='box'" : "") + query.filter(false);
    }

    CompletableFuture<DatabasePool.Page<Pin>> page(UUID player, boolean boxes, ShopSearch.Query query, int offset, int limit) {
        return db.readPage("SELECT id,kind,target" + filter(boxes, query), "position", offset, limit,
                p -> query.bind(p.setString(1, player.toString()), 2, false),
                row -> new Pin(row.getLong(1), row.getString(2), row.getString(3)));
    }

    CompletableFuture<Boolean> change(UUID player, long id, int direction, boolean boxes, ShopSearch.Query query) {
        var owner = player.toString();
        String from = filter(boxes, query);
        return db.writeAsync(s -> {
            com.aether.core.db.SqlSession.ParamBinder bind = p -> {
                int next = query.bind(p.setString(1, owner), 2, false);
                p.setLong(next, id);
            };
            if (direction == 0) return s.update("DELETE" + from + " AND id=?", bind) == 1;
            var current = s.queryOne("SELECT position" + from + " AND id=?", bind, r -> r.getLong(1));
            if (current == null) return false;
            var sql = "SELECT position" + from + " AND position"
                    + (direction < 0 ? "<? ORDER BY position DESC" : ">? ORDER BY position") + " LIMIT 1";
            var adjacent = s.queryOne(sql, p -> {
                int next = query.bind(p.setString(1, owner), 2, false);
                p.setLong(next, current);
            }, r -> r.getLong(1));
            if (adjacent == null) return false;
            int changed = s.update("""
                    UPDATE shop_favorites SET position=CASE position WHEN ? THEN ? ELSE ? END
                    WHERE owner=? AND position IN (?,?)
                    """, p -> p.setLong(1, current).setLong(2, adjacent).setLong(3, current)
                    .setString(4, owner).setLong(5, current).setLong(6, adjacent));
            if (changed != 2) throw new IllegalStateException("Favorite position conflict");
            return true;
        });
    }
}
