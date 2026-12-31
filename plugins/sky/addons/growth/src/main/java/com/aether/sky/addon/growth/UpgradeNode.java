package com.aether.sky.addon.growth;

import com.aether.sky.api.IslandGrowthService;
import com.aether.core.config.YamlCodec;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FormulaEngine;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.AssetKey;
import com.aether.sky.api.SkyProblem;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

record UpgradeNode(String id, Benefit benefit, int base, long step, int limit, int points, CompiledFormula cost,
                   long[] prices, List<String> requires, @Nullable String title, @Nullable String description, String permission) {
    enum Benefit {
        SIZE(IslandGrowthService.SIZE, "addons.chunks", true),
        FLIGHT(IslandGrowthService.FLIGHT, "addons.unlock", true),
        BANK(IslandGrowthService.BANK_CAPACITY, "addons.step", false),
        BOOST(IslandGrowthService.MACHINE_BOOST, "addons.percent", false),
        QUOTA("", "addons.step", true);

        final String key;
        final String unit;
        final boolean quota;

        Benefit(String key, String unit, boolean quota) {
            this.key = key;
            this.unit = unit;
            this.quota = quota;
        }

        static Benefit of(String id) {
            for (var benefit : values()) if (benefit.key.equals(id)) return benefit;
            return QUOTA;
        }
    }

    private static final AtomicLong CONFIG_EPOCH = new AtomicLong();

    record Config(boolean resetKeepsUpgrades, AetherRegistry<UpgradeNode> nodes,
                  @Nullable UpgradeNode bankCapacityNode, @Nullable UpgradeNode machineBoostNode, long epoch) {}

    private record RawNode(int base, long step, int limit, int points, CompiledFormula cost,
                           List<String> requires, String title, String description, String permission) {}
    private record RawConfig(boolean resetKeepsUpgrades, Map<String, RawNode> nodes) {}

    private static final YamlCodec<CompiledFormula> COST_CODEC = FormulaEngine.codec(List.of("level"));
    private static final YamlCodec<RawNode> NODE_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, Integer.MAX_VALUE).optional("base", 0),
            YamlCodec.longRange(1L, Long.MAX_VALUE).optional("step", 1L),
            YamlCodec.intRange(1, 1000).optional("limit", 1),
            YamlCodec.intRange(0, Integer.MAX_VALUE).optional("points", 1),
            COST_CODEC.optional("cost", FormulaEngine.compile("0", "level")),
            YamlCodec.STRING_LIST.optional("requires", List.of()),
            YamlCodec.STRING.optional("title", ""),
            YamlCodec.STRING.optional("description", ""),
            YamlCodec.STRING.optional("permission", ""),
            RawNode::new);
    private static final YamlCodec<RawConfig> RAW_CONFIG_CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("reset-keeps-upgrades", true),
            YamlCodec.mapOf(NODE_CODEC).required("nodes"),
            RawConfig::new);

    static final YamlCodec<Config> CONFIG_CODEC = RAW_CONFIG_CODEC.flatMap((raw, node, diag) -> {
        try {
            var tree = buildTree(raw.nodes);
            return new Config(raw.resetKeepsUpgrades, tree,
                    tree.find(Benefit.BANK.key), tree.find(Benefit.BOOST.key), CONFIG_EPOCH.incrementAndGet());
        } catch (IllegalArgumentException | ArithmeticException ex) {
            diag.error(node.span(), node.path(), String.valueOf(ex.getMessage()));
            return null;
        }
    });

    static AetherRegistry<UpgradeNode> parse(com.aether.core.config.YamlSection section) {
        return buildTree(YamlCodec.mapOf(NODE_CODEC).decodeOrThrow(section));
    }

    private static AetherRegistry<UpgradeNode> buildTree(Map<String, RawNode> rawNodes) {
        var tree = AetherRegistry.<UpgradeNode>create("sky_upgrades");
        for (var entry : rawNodes.entrySet()) {
            String id = AssetKey.parse(entry.getKey()).shortKey();
            if (id.length() > 64 || tree.find(id) != null) throw new IllegalArgumentException("Invalid or duplicate node " + id);
            tree.register(id, toNode(id, entry.getValue()));
        }
        var checked = new HashSet<String>();
        for (UpgradeNode node : tree.values()) node.validate(tree, new HashSet<>(), checked);
        return tree;
    }

    private static UpgradeNode toNode(String id, RawNode r) {
        String title = r.title.isBlank() ? null : r.title;
        String desc = r.description.isBlank() ? null : r.description;
        long total = Math.addExact(r.base, Math.multiplyExact(r.step, r.limit));
        var benefit = Benefit.of(id);
        if (benefit != Benefit.BANK) Math.toIntExact(total);
        long[] prices = new long[r.limit + 1];
        for (int i = 1; i <= r.limit; i++) {
            double amount = r.cost.evaluate(i);
            if (!Double.isFinite(amount) || amount < 0 || amount > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException(id);
            }
            prices[i] = (long) Math.ceil(amount);
        }
        var requires = r.requires.stream().map(parent -> AssetKey.parse(parent).shortKey()).distinct().toList();
        return new UpgradeNode(id, benefit, r.base, r.step, r.limit, r.points, r.cost, prices, requires, title, desc, r.permission.strip());
    }

    private void validate(AetherRegistry<UpgradeNode> tree, Set<String> path, Set<String> checked) {
        if (checked.contains(id)) return;
        if (!path.add(id)) throw new IllegalArgumentException("Cycle: " + id);
        for (String parent : requires) {
            var dependency = tree.find(parent);
            if (dependency == null) throw new IllegalArgumentException("Unknown prerequisite " + parent + " for " + id);
            dependency.validate(tree, path, checked);
        }
        path.remove(id);
        checked.add(id);
    }

    // A reduced cap affects benefits and points without deleting previously purchased tiers.
    int activeTier(int purchased) { return Math.min(purchased, limit); }

    long price(int next) {
        if (next <= 0 || next > limit) throw new SkyProblem("addons.limit");
        return prices[next];
    }
}
