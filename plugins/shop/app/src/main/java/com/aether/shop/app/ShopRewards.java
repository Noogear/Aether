package com.aether.shop.app;

import com.aether.core.config.YamlCodec;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlSession;
import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionParser;
import com.aether.core.execution.CompiledText;
import com.aether.core.execution.ExecutionContext;
import com.aether.shop.api.MarketQuote;
import org.bukkit.Bukkit;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** 只有交付后的购买或已入账的出售才有奖励。跨插件命令没有回执，逐条记录派发边界。 */
final class ShopRewards {
    record Rule(CompiledText command, boolean replayable) {}
    record Task(String id, String command) {}
    static final YamlCodec<Rule> RULE = YamlCodec.record(ActionParser.core().nodeCodec()
            .validate(action -> action instanceof ActionNode.ConsoleCmd, "Expected a console: reward")
            .map(node -> ((ActionNode.ConsoleCmd) node).command()).required("action"),
            YamlCodec.BOOL.required("replayable"), Rule::new);
    private final AtomicBoolean running = new AtomicBoolean();
    private final AetherShopPlugin plugin;

    ShopRewards(AetherShopPlugin plugin) { this.plugin = plugin; }

    static SchemaMigration schema() {
        return new SchemaMigration(4, "Durable post-settlement rewards", List.of("""
                CREATE TABLE shop_rewards (
                  id TEXT PRIMARY KEY, op_id TEXT NOT NULL REFERENCES shop_tx_intents(op_id),
                  command TEXT NOT NULL, replayable INTEGER NOT NULL, state TEXT NOT NULL, reviewer TEXT)
                """, "CREATE INDEX reward_action ON shop_rewards(state)",
                "CREATE INDEX reward_owner ON shop_rewards(op_id)"));
    }

    static void stage(SqlSession s, MarketQuote quote, List<Rule> rules) {
        if (rules.isEmpty()) return;
        var context = ExecutionContext.create();
        context.setVar("player", quote.player().toString());
        context.setVar("quantity", quote.quantity());
        context.setVar("product", quote.product());
        context.setVar("operation", quote.operation().toString());
        for (var rule : rules) {
            var id = UUID.randomUUID().toString();
            context.setVar("reward", id);
            var command = rule.command().evaluate(context);
            if (command.isBlank() || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("Invalid reward command");
            }
            s.update("INSERT INTO shop_rewards VALUES (?,?,?,?,'WAITING',NULL)",
                    p -> p.setString(1, id).setString(2, quote.operation().toString())
                            .setString(3, command).setInt(4, rule.replayable() ? 1 : 0));
        }
    }

    static void delivered(SqlSession s, UUID ticket) {
        s.update("""
                UPDATE shop_rewards SET state='READY' WHERE state='WAITING' AND op_id=(
                  SELECT op_id FROM shop_tx_intents WHERE delivery_ticket_id=? AND kind='BUY' AND state='SETTLED')
                """, p -> p.setString(1, ticket.toString()));
    }

    static void settled(SqlSession s, ShopIntent intent, boolean paid) {
        if (paid && intent.buying()) return;
        s.update("UPDATE shop_rewards SET state=? WHERE op_id=? AND state='WAITING'",
                p -> p.setString(1, paid ? "READY" : "VOID").setString(2, intent.op().toString()));
    }

    static void recover(DatabasePool db) {
        db.writeTransactionVoid(s -> s.update("""
                UPDATE shop_rewards SET state=CASE WHEN replayable=1 THEN 'READY' ELSE 'REWARD_REVIEW' END
                WHERE state='DISPATCHING'
                """, SqlSession.ParamBinder.NONE));
    }

    static List<Task> next(DatabasePool db) {
        return db.read(s -> s.queryList("SELECT id,command FROM shop_rewards WHERE state='READY' ORDER BY rowid LIMIT 32",
                SqlSession.ParamBinder.NONE, r -> new Task(r.getString(1), r.getString(2))));
    }

    static boolean claim(DatabasePool db, Task task) {
        return db.writeTransaction(s -> s.update("UPDATE shop_rewards SET state='DISPATCHING' WHERE id=? AND state='READY'",
                p -> p.setString(1, task.id())) == 1);
    }

    static void finish(DatabasePool db, Task task, boolean dispatched) {
        db.writeTransactionVoid(s -> {
            if (s.update("UPDATE shop_rewards SET state=? WHERE id=? AND state='DISPATCHING'",
                    p -> p.setString(1, dispatched ? "SENT" : "REWARD_REVIEW").setString(2, task.id())) != 1) {
                throw new IllegalStateException("Reward not claimed " + task.id());
            }
        });
    }

    static boolean review(DatabasePool db, UUID id, String reviewer, boolean retry) {
        return db.writeTransaction(s -> s.update("""
                UPDATE shop_rewards SET state=?,reviewer=? WHERE id=? AND state='REWARD_REVIEW'
                """, p -> p.setString(1, retry ? "READY" : "SENT").setString(2, reviewer).setString(3, id.toString())) == 1);
    }

    void poll() {
        var shop = plugin.active();
        if (shop == null || !running.compareAndSet(false, true)) return;
        var db = shop.journal().pool();
        shop.io().supply(() -> next(db)).thenCompose(tasks -> {
            var chain = CompletableFuture.<Void>completedFuture(null);
            for (var task : tasks) {
                chain = chain.thenComposeAsync(_ -> claim(db, task) ? dispatch(shop, task)
                        : CompletableFuture.completedFuture(null), shop.io());
            }
            return chain;
        }).whenComplete((v, error) -> {
            running.set(false);
            if (error != null) plugin.getSLF4JLogger().error("Reward processing failed", error);
        });
    }

    private CompletableFuture<Void> dispatch(ShopSettlement shop, Task task) {
        return plugin.scheduler().supplyGlobal(() -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), task.command()))
                .handleAsync((sent, error) -> {
                    boolean success = Boolean.TRUE.equals(sent);
                    if (!success) plugin.getSLF4JLogger().warn("Reward requires review {}", task.id(), error);
                    finish(shop.journal().pool(), task, success);
                    return null;
                }, shop.io());
    }
}
