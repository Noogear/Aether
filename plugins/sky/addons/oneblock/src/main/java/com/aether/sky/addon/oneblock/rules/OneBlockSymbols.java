package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlSection;
import com.aether.core.io.NamedLongState.Layout;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockState;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.pack.OneBlockDomain;
import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;

/** Unified symbol and slot allocator using singular-domain.id(.sub) names. */
public final class OneBlockSymbols {
    /** Internal OneBlock record {@code Asset}. */
    public record Asset(
            String id, String name, int slot, int product, int min, int max,
            boolean wallet, boolean shared, boolean counter, boolean active
    ) {
        public String caption() {
            int split = id.indexOf("__");
            return split < 1 || id.startsWith("__0_", split) ? name : "[" + id.substring(0, split) + "] " + name;
        }
        public boolean storable() { return slot >= 0 && !shared && !wallet && !counter; }
        public long balance(OneBlockGame j) { return shared ? j.shared.getLong(id) : j.read(slot); }

        public void grant(OneBlockGame j, long amount) {
            if (amount < 0) throw new IllegalArgumentException("Negative grant");
            if (!active) return;
            if (wallet) j.income(amount);
            else if (shared) j.shared.put(id, Math.addExact(balance(j), amount));
            else j.change(slot, amount);
        }

        public void assign(OneBlockGame j, long value) {
            if (value < 0) throw new IllegalArgumentException("Negative assign");
            if (!active) return;
            if (wallet || shared) throw new IllegalStateException("Only personal non-wallet assets support set");
            j.write(slot, value);
        }

        public boolean pay(OneBlockGame j, long amount) {
            if (amount == 0) return true;
            if (!active || counter || amount < 0 || balance(j) < amount) return false;
            if (wallet) return j.pay(amount);
            if (shared) j.shared.put(id, balance(j) - amount);
            else j.change(slot, -amount);
            return true;
        }
    }

    public final Layout player = OneBlockState.layout(false);
    public final Layout run = OneBlockState.layout(true);
    public final Map<String, Asset> assets = new LinkedHashMap<>();
    public final Map<String, String> stateKinds = new LinkedHashMap<>();
    public final Int2ObjectMap<Asset> products = new Int2ObjectAVLTreeMap<>();
    public final Object2IntLinkedOpenHashMap<String> slots = new Object2IntLinkedOpenHashMap<>();
    public final Set<String> enabled = new HashSet<>();
    public final Set<String> debug = new HashSet<>();
    private final Map<String, String> identities;
    public final int wallet;
    public final String tender;
    public final Map<String, String> labels;

    public OneBlockSymbols(OneBlockContent source) {
        identities = Map.copyOf(source.identities);
        labels = source.labels();
        wallet = registerAssets(source);
        tender = assets.values().stream().filter(Asset::wallet).map(Asset::id).findFirst().orElse("");
        for (var domain : OneBlockDomain.SYMBOLS) {
            if (!domain.stateful()) continue;
            source.all(domain.group).forEach((id, row) -> {
                if (flag(row, "enabled", true)) enabled.add(domain.key(id));
                if (flag(row, "debug", false)) debug.add(id);
                declare(domain, id, row);
            });
        }
        player.seal();
        run.seal();
    }

    private int registerAssets(OneBlockContent source) {
        int tender = Integer.MAX_VALUE;
        for (var e : source.all("assets").entrySet()) {
            String id = e.getKey();
            var item = compileAsset(id, e.getValue(), flag(e.getValue(), "enabled", true));
            assets.put(id, item);
            if (item.wallet()) {
                if (tender != Integer.MAX_VALUE) throw error(e.getValue(), "wallet", "重复结算币");
                tender = item.slot();
            }
            if (item.product > 0 && products.put(item.product, item) != null) {
                throw error(e.getValue(), "product", "市场编号重复");
            }
        }
        return tender;
    }

    private Asset compileAsset(String id, YamlSection y, boolean active) {
        boolean counter = isCounterKind(y);
        if (counter) named(y);
        else named(y, "wallet", "market");
        String scope = y.string("scope", "player");
        boolean shared = scope.equals("island");
        if (counter && shared) throw error(y, "scope", "counter 不支持 island 作用域");
        boolean temporary = !shared && temporary(y, "player");
        int slot = shared ? Integer.MAX_VALUE : allocate("asset." + id, temporary);
        if (active) enabled.add("asset." + id);
        return counter
                ? new Asset(id, y.string("name", id), slot, 0, 1, 1000000000, false, false, true, active)
                : buildCurrency(id, y, slot, shared, temporary, active);
    }

    private static boolean isCounterKind(YamlSection y) {
        return switch (text(y, "kind")) {
            case "currency" -> false;
            case "counter" -> true;
            default -> throw error(y, "kind", "assets.kind 仅支持 currency 或 counter");
        };
    }

    private static Asset buildCurrency(String id, YamlSection y, int slot, boolean shared, boolean temporary, boolean active) {
        boolean tradable = y.contains("market");
        boolean main = flag(y, "wallet", false);
        validateAsset(y, shared || temporary, tradable, main);
        int product = 0;
        int min = 1;
        int max = 1000000000;
        if (tradable) {
            YamlSection market = y.section("market");
            keys(market, "product", "min", "max");
            product = number(market, "product", 1, 1000000);
            min = market.contains("min") ? number(market, "min", 1, 1000000000) : 1;
            max = market.contains("max") ? number(market, "max", min, 1000000000) : 1000000000;
        }
        return new Asset(id, text(y, "name"), slot, active ? product : 0, min, max, main, shared, false, active);
    }

    private static void validateAsset(YamlSection y, boolean limited, boolean tradable, boolean main) {
        if (limited && (tradable || main)) throw error(y, "scope", "只有永久个人货币可交易或结算");
        if (main && tradable) throw error(y, "market", "结算币不可同时上架市场");
    }

    private void declare(OneBlockDomain domain, String id, YamlSection y) {
        if (!domain.accepts(text(y, "kind"))) throw error(y, "kind", "非法的 " + domain.group + " 类型");
        switch (domain) {
            case UPGRADE -> declareUpgrade(id, y);
            case STATE -> declareState(id, y);
            case EVENT -> declareEvent(id, y);
            case CHALLENGE -> declareChallenge(id, y);
            default -> throw new IllegalArgumentException(domain.group);
        }
    }

    private void declareUpgrade(String id, YamlSection y) {
        String kind = text(y, "kind");
        boolean recipe = kind.equals("recipe");
        boolean temp = temporary(y, recipe ? "run" : "player");
        if (recipe && !temp) throw error(y, "scope", "recipe 必须使用 run 作用域");
        allocate("upgrade." + id, temp);
        if (!recipe) allocate("upgrade." + id + ".pity", temp);
    }

    private void declareState(String id, YamlSection y) {
        String kind = text(y, "kind");
        if (!temporary(y, "run")) throw error(y, "scope", "states 必须使用 run 作用域");
        stateKinds.put(id, kind);
        allocate("state." + id, true);
        if (kind.equals("gauge")) {
            allocate("state." + id + ".charge", true);
        } else if (kind.equals("per-block")) {
            allocate("state." + id + ".budget", true);
            allocate("state." + id + ".normal", true);
            allocate("state." + id + ".burst", true);
        }
    }

    private void declareEvent(String id, YamlSection y) {
        String kind = text(y, "kind");
        boolean temp = temporary(y, "player");
        switch (kind) {
            case "random" -> {
                allocate("event." + id + ".pity", temp);
                allocate("event." + id + ".hits", true);
                allocate("event." + id + ".pool", true);
            }
            case "guarantee" -> {
                if (temp) throw error(y, "scope", "guarantee 必须使用 player 作用域");
                allocate("event." + id + ".earned", false);
                allocate("event." + id + ".pass", true);
            }
            case "once", "reserve" -> allocate("event." + id, temp);
            default -> throw error(y, "kind", "events.kind 仅支持 random、guarantee、once、reserve");
        }
    }

    private void declareChallenge(String id, YamlSection y) {
        if (!temporary(y, "run")) throw error(y, "scope", "challenges 必须使用 run 作用域");
        allocate("challenge." + id, true);
    }

    public boolean isStateKind(String id, String expected) {
        return expected.equals(stateKinds.get(id));
    }

    private static boolean temporary(YamlSection y, String fallback) {
        return switch (y.string("scope", fallback)) {
            case "player" -> false;
            case "run" -> true;
            default -> throw error(y, "scope", "仅货币支持 island，其余使用 player 或 run");
        };
    }

    private int allocate(String key, boolean temp) {
        String persistent = identities.getOrDefault(key, key);
        int code = temp ? ~run.register(persistent) : player.register(persistent);
        if (slots.containsKey(key)) throw new IllegalArgumentException("重复符号 " + key);
        slots.put(key, code);
        return code;
    }

    public boolean active(String symbol) {
        int first = symbol.indexOf('.');
        int second = symbol.indexOf('.', first + 1);
        String owner = second < 0 ? symbol : symbol.substring(0, second);
        return enabled.contains(owner);
    }

    public int slot(String id) {
        if (!slots.containsKey(id)) throw new IllegalArgumentException("未知状态 " + id);
        return slots.getInt(id);
    }

    public Asset asset(YamlSection y, String id) {
        Asset a = assets.get(id);
        if (a == null) throw error(y, "", "未知资产 " + id);
        return a;
    }

    public Asset currency(YamlSection y, String id) {
        var a = asset(y, id);
        if (a.counter) throw error(y, id, "计数器不能用于交易或扣费");
        return a;
    }

    public Asset personalCurrency(YamlSection y, String id) {
        var a = currency(y, id);
        if (a.shared) throw error(y, id, "岛屿资产只在事务配方中使用");
        return a;
    }
}
