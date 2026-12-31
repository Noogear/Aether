package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlSection;
import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.aether.sky.addon.oneblock.OneBlockContent.*;

/** Unified symbol and slot allocator using singular-domain.id(.sub) names. */
final class OneBlockSymbols {
    record Asset(
            String id, String name, int slot, int product, int min, int max,
            boolean wallet, boolean shared, boolean counter, boolean active
    ) {
        String caption() {
            int split = id.indexOf("__");
            return split < 1 || id.startsWith("__0_", split) ? name : "[" + id.substring(0, split) + "] " + name;
        }
        boolean storable() { return slot >= 0 && !shared && !wallet && !counter; }
        long balance(OneBlockGame j) { return shared ? j.shared.getLong(id) : j.read(slot); }

        void grant(OneBlockGame j, long amount) {
            if (amount < 0) throw new IllegalArgumentException("Negative grant");
            if (!active) return;
            if (wallet) j.income(amount);
            else if (shared) j.shared.put(id, Math.addExact(balance(j), amount));
            else j.change(slot, amount);
        }

        void assign(OneBlockGame j, long value) {
            if (value < 0) throw new IllegalArgumentException("Negative assign");
            if (!active) return;
            if (wallet || shared) throw new IllegalStateException("Only personal non-wallet assets support set");
            j.write(slot, value);
        }

        boolean pay(OneBlockGame j, long amount) {
            if (amount == 0) return true;
            if (!active || counter || amount < 0 || balance(j) < amount) return false;
            if (wallet) return j.pay(amount);
            if (shared) j.shared.put(id, balance(j) - amount);
            else j.change(slot, -amount);
            return true;
        }
    }

    static final List<String> LABEL_GROUPS = List.of("assets", "upgrades", "states", "events", "challenges");
    static final List<String> STATEFUL_GROUPS = List.of("upgrades", "states", "events", "challenges");
    private static final Map<String, String> SINGULAR = Map.of(
            "assets", "asset", "upgrades", "upgrade", "states", "state",
            "events", "event", "challenges", "challenge", "worlds", "world",
            "services", "service", "buttons", "button"
    );
    private static final Map<String, String> PLURAL = Map.of(
            "asset", "assets", "upgrade", "upgrades", "state", "states",
            "event", "events", "challenge", "challenges", "world", "worlds",
            "service", "services", "button", "buttons"
    );

    static String singular(String group) { return SINGULAR.get(group); }

    final OneBlockState.Layout player = new OneBlockState.Layout(false);
    final OneBlockState.Layout run = new OneBlockState.Layout(true);
    final Map<String, Asset> assets = new LinkedHashMap<>();
    final Map<String, String> stateKinds = new LinkedHashMap<>();
    final Int2ObjectMap<Asset> products = new Int2ObjectAVLTreeMap<>();
    final Object2IntLinkedOpenHashMap<String> slots = new Object2IntLinkedOpenHashMap<>();
    final Set<String> enabled = new HashSet<>();
    final Set<String> debug = new HashSet<>();
    private final Map<String, String> identities;
    final int wallet;
    final String tender;
    final Map<String, String> labels;

    OneBlockSymbols(OneBlockContent source) {
        identities = Map.copyOf(source.identities);
        labels = source.labels();
        wallet = registerAssets(source);
        tender = assets.values().stream().filter(Asset::wallet).map(Asset::id).findFirst().orElse("");
        for (String group : STATEFUL_GROUPS) {
            source.all(group).forEach((id, row) -> {
                if (flag(row, "enabled", true)) enabled.add(key(group, id));
                if (flag(row, "debug", false)) debug.add(id);
                declare(group, id, row);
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

    private void declare(String group, String id, YamlSection y) {
        switch (group) {
            case "upgrades" -> declareUpgrade(id, y);
            case "states" -> declareState(id, y);
            case "events" -> declareEvent(id, y);
            case "challenges" -> declareChallenge(id, y);
            default -> throw new IllegalArgumentException(group);
        }
    }

    private void declareUpgrade(String id, YamlSection y) {
        String kind = text(y, "kind");
        boolean recipe = kind.equals("recipe");
        if (!recipe && !kind.equals("level")) throw error(y, "kind", "upgrades.kind 仅支持 level 或 recipe");
        boolean temp = temporary(y, recipe ? "run" : "player");
        if (recipe && !temp) throw error(y, "scope", "recipe 必须使用 run 作用域");
        allocate("upgrade." + id, temp);
        if (!recipe) allocate("upgrade." + id + ".pity", temp);
    }

    private static final Set<String> SIMPLE_STATES = Set.of("passive", "timed", "per-run");

    private void declareState(String id, YamlSection y) {
        String kind = text(y, "kind");
        if (!temporary(y, "run")) throw error(y, "scope", "states 必须使用 run 作用域");
        stateKinds.put(id, kind);
        allocate("state." + id, true);
        if (SIMPLE_STATES.contains(kind)) return;
        if (kind.equals("gauge")) {
            allocate("state." + id + ".charge", true);
        } else if (kind.equals("per-block")) {
            allocate("state." + id + ".budget", true);
            allocate("state." + id + ".normal", true);
            allocate("state." + id + ".burst", true);
        } else {
            throw error(y, "kind", "states.kind 仅支持 passive、timed、gauge、per-block、per-run");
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
        String kind = text(y, "kind");
        if (!kind.equals("realm") && !kind.equals("dungeon")) {
            throw error(y, "kind", "challenges.kind 仅支持 realm 或 dungeon");
        }
        if (!temporary(y, "run")) throw error(y, "scope", "challenges 必须使用 run 作用域");
        allocate("challenge." + id, true);
    }

    static String key(String group, String id) {
        return SINGULAR.getOrDefault(group, group) + "." + id;
    }

    static @org.jspecify.annotations.Nullable String pluralGroup(String singular) {
        return PLURAL.get(singular);
    }

    boolean isStateKind(String id, String expected) {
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

    boolean active(String symbol) {
        int first = symbol.indexOf('.');
        int second = symbol.indexOf('.', first + 1);
        String owner = second < 0 ? symbol : symbol.substring(0, second);
        return enabled.contains(owner);
    }

    int slot(String id) {
        if (!slots.containsKey(id)) throw new IllegalArgumentException("未知状态 " + id);
        return slots.getInt(id);
    }

    Asset asset(YamlSection y, String id) {
        Asset a = assets.get(id);
        if (a == null) throw error(y, "", "未知资产 " + id);
        return a;
    }

    Asset currency(YamlSection y, String id) {
        var a = asset(y, id);
        if (a.counter) throw error(y, id, "计数器不能用于交易或扣费");
        return a;
    }

    Asset personalCurrency(YamlSection y, String id) {
        var a = currency(y, id);
        if (a.shared) throw error(y, id, "岛屿资产只在事务配方中使用");
        return a;
    }
}
