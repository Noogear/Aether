package com.aether.sky.addon.scanner;

import com.aether.core.config.YamlLoader;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UpgradeNodeTest {
    @Test void formulasAndDependencies() {
        var tree = UpgradeNode.parse(YamlLoader.loadStream(getClass().getResourceAsStream("/upgrades.yml")));
        assertEquals(40000, tree.require("size").price(2));
        assertEquals(10_000_000_000L, tree.require("bank_capacity_minor").step() * 10);
        assertThrows(IllegalStateException.class, () -> tree.require("island_fly").price(2));
        assertThrows(IllegalArgumentException.class, () -> UpgradeNode.parse(YamlLoader.parseString("a: {requires: [b]}\nb: {requires: [a]}")));
        assertThrows(IllegalArgumentException.class, () -> UpgradeNode.parse(YamlLoader.parseString("a: {cost: '-1'}")));
    }
}
