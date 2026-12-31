package com.aether.sky.addon.oneblock.storage;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlDialect;
import com.aether.core.db.SqlSession;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.addon.oneblock.storage.OneBlockRun.Snapshot;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.UnaryOperator;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;

/** All durable game decisions, including shared island assets, settle on the Sky connection. */
public final class OneBlockLedger {
    /** Internal OneBlock record {@code Gate}. */
    public record Gate(int rank, int frames, boolean open) {
        public static final Gate CLOSED = new Gate(0, 0, false);
        public boolean funded(OneBlockPack rules) {
            return rules.on(OneBlockServices.Kind.GATE) && rank >= rules.portal.islandRank && frames >= rules.portal.required;
        }
    }
    /** Internal OneBlock record {@code Listing}. */
    public record Listing(long id, String seller, String item, long price, String wallet) {}
    /** Internal OneBlock record {@code Receipt}. */
    public record Receipt(boolean accepted, @Nullable Gate gate) {}
    private static final Receipt DENIED = new Receipt(false, null);
    private final Map<String, Map<UUID, Gate>> gates = new ConcurrentHashMap<>();
    public final String players;
    public final String runs;
    private final String islands;
    private final String market;
    private final String pot;
    private final String shared;
    private final String savePlayer;
    private final String saveRun;
    private final boolean maria;

    public OneBlockLedger(DatabasePool pool, UnaryOperator<String> names) {
        players = names.apply("sky_oneblock_player_state");
        runs = names.apply("sky_oneblock_run_state");
        islands = names.apply("sky_oneblock_island_state");
        shared = names.apply("sky_oneblock_shared");
        market = names.apply("sky_oneblock_market");
        pot = names.apply("sky_oneblock_prize");
        maria = pool.dialect() == SqlDialect.MARIADB;
        savePlayer = "INSERT INTO " + players + "(player_id,profile,board_id) VALUES(?,?,?)" + (maria
                ? " ON DUPLICATE KEY UPDATE profile=VALUES(profile)"
                : " ON CONFLICT(player_id,board_id) DO UPDATE SET profile=excluded.profile");
        saveRun = "INSERT INTO " + runs + "(island_id,player_id,run_data,anchors,board_id) SELECT ?,?,?,?,? FROM "
                + names.apply("sky_islands") + " WHERE id=? AND ?=0" + (maria
                ? " ON DUPLICATE KEY UPDATE run_data=VALUES(run_data),anchors=VALUES(anchors)"
                : " ON CONFLICT(island_id,player_id,board_id) DO UPDATE SET run_data=excluded.run_data,anchors=excluded.anchors")
                + ",contract=CASE WHEN ?=1 THEN contract ELSE NULL END";
        create(pool, names.apply("sky_islands"));
        pool.read(sql -> {
            loadGates(sql);
            return null;
        });
    }

    public void loadGates(SqlSession sql) {
        gates.clear();
        sql.forEachRow("SELECT island_id,highest,frames,opened,board_id FROM " + islands, q -> {},
                row -> index(row.getString(5)).put(UUID.fromString(row.getString(1)), new Gate(row.getInt(2), row.getInt(3), row.getBoolean(4))));
    }

    private void create(DatabasePool pool, String parent) {
        String foreign = "FOREIGN KEY(island_id) REFERENCES " + parent + "(id) ON DELETE CASCADE)";
        String board = "board_id VARCHAR(255) NOT NULL,";
        String blob = maria ? "MEDIUMBLOB" : "BLOB";
        pool.migrate("sky_oneblock_cycle", List.of(new SchemaMigration(1, "OneBlock careers", List.of(
                "CREATE TABLE " + players + "(" + board + "player_id VARCHAR(36) NOT NULL,profile " + blob + " NOT NULL,PRIMARY KEY(player_id,board_id))",
                "CREATE TABLE " + runs + "(" + board + "island_id VARCHAR(36) NOT NULL,player_id VARCHAR(36) NOT NULL,"
                        + "run_data " + blob + " NOT NULL,anchors " + blob + " NOT NULL,contract " + blob + ",PRIMARY KEY(island_id,player_id,board_id)," + foreign,
                "CREATE INDEX idx_ob_run_player ON " + runs + "(player_id)",
                "CREATE TABLE " + islands + "(" + board + "island_id VARCHAR(36) NOT NULL,highest INT NOT NULL,"
                        + "frames INT NOT NULL,opened INT NOT NULL,PRIMARY KEY(island_id,board_id)," + foreign,
                "CREATE TABLE " + shared + "(" + board + "island_id VARCHAR(36) NOT NULL,asset VARCHAR(96) NOT NULL,"
                        + "amount BIGINT NOT NULL,PRIMARY KEY(island_id,board_id,asset)," + foreign,
                "CREATE TABLE " + market + "(" + board + "lot BIGINT PRIMARY KEY,seller VARCHAR(36) NOT NULL,"
                        + "wallet VARCHAR(96) NOT NULL,item VARCHAR(96) NOT NULL,price BIGINT NOT NULL,sold INT NOT NULL)",
                "CREATE INDEX idx_ob_seller ON " + market + "(board_id,seller,sold)",
                "CREATE INDEX idx_ob_lots ON " + market + "(board_id,sold,lot)",
                "CREATE TABLE " + pot + "(board_id VARCHAR(255) PRIMARY KEY,amount BIGINT NOT NULL)"))));
    }

    public void save(SqlSession sql, List<Snapshot> rows) {
        sql.batch(savePlayer, rows, (q, r) -> q.setString(1, r.player().toString()).setBytes(2, r.profile()).setString(3, r.storage()));
        sql.batch(saveRun, rows, (q, r) -> q.setString(1, r.island().toString()).setString(2, r.player().toString())
                .setBytes(3, r.state()).setBytes(4, r.anchors())
                .setString(5, r.storage()).setString(6, r.island().toString())
                .setInt(7, r.retired() ? 1 : 0).setInt(8, r.inFlight() ? 1 : 0));
    }

    private Map<UUID, Gate> index(String space) {
        return gates.computeIfAbsent(space, ignored -> new ConcurrentHashMap<>());
    }

    public Gate gate(UUID id, OneBlockPack plan) {
        var group = gates.get(plan.storage);
        return group == null ? Gate.CLOSED : group.getOrDefault(id, Gate.CLOSED);
    }

    public void publish(UUID island, OneBlockPack plan, Gate gate) {
        index(plan.storage).merge(island, gate, (a, b) -> new Gate(Math.max(a.rank, b.rank), Math.max(a.frames, b.frames), a.open || b.open));
    }

    public void forget(UUID id) { gates.values().forEach(index -> index.remove(id)); }

    public void reset(SqlSession sql, UUID id) {
        sql.update("DELETE FROM " + shared + " WHERE island_id=?", q -> q.setString(1, id.toString()));
        sql.update("DELETE FROM " + runs + " WHERE island_id=?", q -> q.setString(1, id.toString()));
        sql.update("DELETE FROM " + islands + " WHERE island_id=?", q -> q.setString(1, id.toString()));
    }

    public Receipt apply(SqlSession sql, OneBlockRun run, OneBlockGame j, Choice c) {
        j.frame.role = c.role();
        if (!available(j, c.action())) return DENIED;
        boolean eligible = c.action() == Action.REBIRTH && j.on(OneBlockServices.Kind.POOL) && j.rules.economy.when.test(j.frame);
        Gate gate = null;
        if (changesGate(c.action())) {
            gate = changeGate(sql, j, c);
            if (gate == null) return DENIED;
        } else if (!applyPersonal(sql, j, c)) return DENIED;
        if (j.get(FEE) > 0 || eligible) jackpot(sql, j, eligible);
        save(sql, List.of(run.snapshot(j)));
        if (c.action() == Action.CHALLENGE) saveContract(sql, j);
        return new Receipt(true, gate);
    }

    private static boolean changesGate(Action action) {
        return action == Action.OPEN || action == Action.CONTRIBUTE || action == Action.REBIRTH;
    }

    private void saveContract(SqlSession sql, OneBlockGame j) {
        sql.update("UPDATE " + runs + " SET contract=? WHERE island_id=? AND player_id=? AND board_id=?", q ->
                q.setBytes(1, j.rules.contract).setString(2, j.island.toString()).setString(3, j.player.toString()).setString(4, j.rules.storage));
    }

    private static boolean available(OneBlockGame j, Action action) {
        if (!action.enabled(j.rules)) return false;
        return switch (action) {
            case BUY, SELL -> j.on(OneBlockServices.Kind.MARKET);
            case OPEN, CONTRIBUTE -> j.on(OneBlockServices.Kind.GATE);
            case WITHDRAW -> j.on(OneBlockServices.Kind.BRIDGE);
            default -> true;
        };
    }

    private boolean applyPersonal(SqlSession sql, OneBlockGame j, Choice c) {
        return switch (c.action()) {
            case BUY, CANCEL -> take(sql, j, c);
            case SELL -> list(sql, j, c);
            case COLLECT -> collect(sql, j);
            case UPGRADE -> j.rules.mechanics.recipes.containsKey(c.id()) ? recipe(sql, j, c) : OneBlockDecisions.apply(j, c);
            default -> OneBlockDecisions.apply(j, c);
        };
    }

    private boolean recipe(SqlSession sql, OneBlockGame j, Choice c) {
        var recipe = j.rules.mechanics.recipes.get(c.id());
        if (recipe == null) return false;
        if (!recipe.shared() && !recipe.usesGate()) return OneBlockDecisions.apply(j, c);
        String id = j.island.toString();
        j.gate(lockIsland(sql, id, j.rules.storage).open);
        if (!recipe.shared()) return OneBlockDecisions.apply(j, c);
        sql.forEachRow("SELECT asset,amount FROM " + shared + " WHERE island_id=? AND board_id=?" + lock(),
                q -> q.setString(1, id).setString(2, j.rules.storage),
                row -> j.shared.put(row.getString(1), row.getLong(2)));
        j.sharedLoaded = true;
        if (!OneBlockDecisions.apply(j, c)) return false;
        String save = "INSERT INTO " + shared + "(island_id,asset,amount,board_id) VALUES(?,?,?,?)" + (maria
                ? " ON DUPLICATE KEY UPDATE amount=VALUES(amount)"
                : " ON CONFLICT(island_id,board_id,asset) DO UPDATE SET amount=excluded.amount");
        for (var item : j.shared.object2LongEntrySet()) {
            sql.update(save, q -> q.setString(1, id).setString(2, item.getKey()).setLong(3, item.getLongValue()).setString(4, j.rules.storage));
        }
        return true;
    }

    private Gate lockIsland(SqlSession sql, String id, String space) {
        String init = "INSERT INTO " + islands + "(island_id,board_id,highest,frames,opened) VALUES(?,?,0,0,0)";
        sql.update(init + (maria ? " ON DUPLICATE KEY UPDATE island_id=VALUES(island_id)"
                : " ON CONFLICT(island_id,board_id) DO NOTHING"), q -> q.setString(1, id).setString(2, space));
        Gate old = sql.queryOne("SELECT highest,frames,opened FROM " + islands + " WHERE island_id=? AND board_id=?" + lock(),
                q -> q.setString(1, id).setString(2, space), row -> new Gate(row.getInt(1), row.getInt(2), row.getBoolean(3)));
        if (old == null) throw new IllegalStateException("Missing island gate");
        return old;
    }

    private @Nullable Gate changeGate(SqlSession sql, OneBlockGame j, Choice c) {
        if (c.action() != Action.OPEN && !OneBlockDecisions.apply(j, c)) return null;
        String id = j.island.toString();
        var old = lockIsland(sql, id, j.rules.storage);
        return updateGate(sql, j, c, old, id);
    }

    private @Nullable Gate updateGate(SqlSession sql, OneBlockGame j, Choice c, Gate old, String id) {
        if (c.action() == Action.OPEN && (!old.funded(j.rules) || old.open)) return null;
        int frames = old.frames;
        if (c.action() == Action.CONTRIBUTE) {
            if (old.rank < j.rules.portal.islandRank || old.open || c.amount() > j.rules.portal.required - frames) return null;
            frames += c.amount();
        }
        int highest = c.action() == Action.REBIRTH ? Math.max(old.rank, j.rank()) : old.rank;
        var next = new Gate(highest, frames, old.open || c.action() == Action.OPEN);
        sql.update("UPDATE " + islands + " SET highest=?,frames=?,opened=? WHERE island_id=? AND board_id=?", q ->
                q.setInt(1, next.rank).setInt(2, next.frames).setInt(3, next.open ? 1 : 0).setString(4, id).setString(5, j.rules.storage));
        return next;
    }

    private String lock() { return maria ? " FOR UPDATE" : ""; }

    private void jackpot(SqlSession sql, OneBlockGame j, boolean eligible) {
        String space = j.rules.storage;
        String init = "INSERT INTO " + pot + "(board_id,amount) VALUES(?,?)";
        sql.update(init + (maria ? " ON DUPLICATE KEY UPDATE amount=amount+VALUES(amount)"
                        : " ON CONFLICT(board_id) DO UPDATE SET amount=amount+excluded.amount"),
                q -> q.setString(1, space).setLong(2, j.get(FEE)));
        j.set(FEE, 0);
        if (!eligible || j.roll(900) >= j.rules.economy.jackpotChance.chance(j.frame)) return;
        Long amount = sql.queryOne("SELECT amount FROM " + pot + " WHERE board_id=?" + lock(), q -> q.setString(1, space), r -> r.getLong(1));
        if (amount == null) throw new IllegalStateException("Missing OneBlock pool");
        j.add(JACKPOT, amount);
        j.add(COINS, amount);
        sql.update("UPDATE " + pot + " SET amount=0 WHERE board_id=?", q -> q.setString(1, space));
    }

    public List<Listing> listings(SqlSession sql, long after, OneBlockPack plan, @Nullable UUID seller) {
        String scope = seller == null ? " AND wallet=?" : " AND seller=?";
        return sql.queryList("SELECT lot,seller,item,price,wallet FROM " + market + " WHERE board_id=? AND sold=0 AND lot>?" + scope + " ORDER BY lot LIMIT ?",
                q -> {
                    q.setString(1, plan.storage).setLong(2, after);
                    q.setString(3, seller == null ? plan.symbols.tender : seller.toString());
                    q.setInt(4, plan.market.page);
                }, r -> new Listing(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), r.getString(5)));
    }

    public static String marketIds(OneBlockPack rules) {
        var ids = new java.util.StringJoiner(", ");
        rules.symbols.products.forEach((number, asset) -> ids.add(number + "=" + asset.caption()));
        return ids.toString();
    }

    private boolean list(SqlSession sql, OneBlockGame j, Choice c) {
        var item = j.rules.symbols.products.get(c.amount());
        if (item == null || c.value() < item.min() || c.value() > item.max() || c.value() > j.rules.market.maxPrice) return false;
        if (!item.pay(j, 1)) return false;
        sql.update("INSERT INTO " + market + "(lot,seller,item,price,board_id,wallet,sold) VALUES(?,?,?,?,?,?,0)", q ->
                q.setLong(1, ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE))
                        .setString(2, j.player.toString()).setString(3, item.id()).setLong(4, c.value())
                        .setString(5, j.rules.storage).setString(6, j.rules.symbols.tender));
        return true;
    }

    private boolean take(SqlSession sql, OneBlockGame j, Choice c) {
        Listing lot = sql.queryOne("SELECT seller,item,price,wallet FROM " + market + " WHERE lot=? AND sold=0 AND board_id=?" + lock(),
                q -> q.setLong(1, c.value()).setString(2, j.rules.storage),
                r -> new Listing(c.value(), r.getString(1), r.getString(2), r.getLong(3), r.getString(4)));
        boolean cancel = c.action() == Action.CANCEL;
        if (lot == null || lot.seller.equals(j.player.toString()) != cancel) return false;
        if (!cancel && !canBuy(j, lot, c.amount())) return false;
        String action = cancel ? "DELETE FROM " + market : "UPDATE " + market + " SET sold=1";
        if (sql.update(action + " WHERE lot=? AND sold=0", q -> q.setLong(1, lot.id)) != 1) return false;
        if (!cancel) {
            j.add(COINS, -lot.price);
            j.add(TRADED, lot.price);
        }
        settle(j, lot.item, 1);
        return true;
    }

    private static boolean canBuy(OneBlockGame j, Listing lot, int price) {
        var item = j.rules.symbols.assets.get(lot.item);
        return lot.wallet.equals(j.rules.symbols.tender) && lot.price == price && j.get(COINS) >= price
                && item != null && item.storable() && item.product() != 0;
    }

    private static void settle(OneBlockGame j, String asset, long amount) {
        // A market order can outlive its asset definition.
        j.account.state.credit("asset." + asset, amount);
        j.account.revision++;
    }

    private boolean collect(SqlSession sql, OneBlockGame j) {
        String id = j.player.toString();
        List<Listing> sold = sql.queryList("SELECT lot,item,price,wallet FROM " + market + " WHERE seller=? AND sold=1 AND board_id=? LIMIT ?" + lock(),
                q -> q.setString(1, id).setString(2, j.rules.storage).setInt(3, j.rules.market.batch),
                r -> new Listing(r.getLong(1), id, r.getString(2), r.getLong(3), r.getString(4)));
        if (sold.isEmpty()) return false;
        for (Listing sale : sold) {
            if (sql.update("DELETE FROM " + market + " WHERE lot=? AND sold=1", q -> q.setLong(1, sale.id)) != 1) {
                throw new IllegalStateException("Conflicting market collection");
            }
            settle(j, sale.wallet, sale.price);
            j.add(IMPORTED, sale.price);
        }
        return true;
    }
}
