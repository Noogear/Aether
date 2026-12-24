package com.aether.sky.addon.growth;

import com.aether.core.config.YamlLoader;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class UpgradeNodeTest {
    @Test
    void formulasDependenciesAndConfigDefaults() {
        var cfg = UpgradeNode.CONFIG_CODEC.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/upgrades.yml")));
        assertTrue(cfg.resetKeepsUpgrades());
        assertTrue(cfg.epoch() > 0L);
        assertEquals(10_000_000L, cfg.bankCapacityNode().step());
        var tree = cfg.nodes();
        assertEquals(40_000L, tree.require("size").price(2));
        assertEquals(tree.require("size").prices()[2], tree.require("size").price(2));
        assertEquals(100_000_000L, tree.require("bank_capacity_minor").step() * 10);
        assertThrows(IllegalStateException.class, () -> tree.require("island_fly").price(2));
        assertThrows(IllegalArgumentException.class, () -> UpgradeNode.parse(YamlLoader.parseString("a: {requires: [b]}\nb: {requires: [a]}")));
        assertThrows(IllegalArgumentException.class, () -> UpgradeNode.parse(YamlLoader.parseString("a: {cost: '-1'}")));
    }
}
