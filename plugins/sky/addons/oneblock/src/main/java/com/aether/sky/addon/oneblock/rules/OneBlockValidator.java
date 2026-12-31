package com.aether.sky.addon.oneblock.rules;

import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Grant;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Output;
import com.aether.sky.addon.oneblock.rules.OneBlockRewards.Price;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.error;

/** Compile-time cross-domain economy closure validator ensuring enabled costs have reachable producers. */
final class OneBlockValidator {
    private OneBlockValidator() {}

    static void validateCosts(OneBlockContent source, OneBlockPack rules, OneBlockMechanics mechanics,
                              java.util.List<OneBlockRewards.Trigger> suspended) {
        var produced = collectProduced(rules, mechanics);
        // Pausing a cycle suspends its claim producers, but unrelated missing inputs are still errors.
        if (!rules.tracks.enabled && rules.tracks.cap > 0) {
            for (var trigger : suspended) collect(produced, trigger.rewards());
        }
        checkUpgrades(source, rules, mechanics, produced);
        checkBuyableStates(source, rules, mechanics, produced);
        checkChallenges(source, rules, produced);
    }

    private static Set<OneBlockSymbols.Asset> collectProduced(OneBlockPack rules, OneBlockMechanics mechanics) {
        var produced = new HashSet<OneBlockSymbols.Asset>();
        for (var group : mechanics.allTriggers()) for (var trigger : group) collect(produced, trigger.rewards());
        for (var event : mechanics.encounters.values()) {
            collect(produced, event.grant());
            if (event.pool() == null) continue;
            collect(produced, event.pool().normal());
            collect(produced, event.pool().success());
        }
        for (var recipe : mechanics.recipes.values()) collect(produced, recipe.rewards());
        for (var card : rules.expeditions.realms.values()) collect(produced, card.rewards());
        for (var card : rules.expeditions.dungeons.values()) collect(produced, card.rewards());
        return produced;
    }

    private static void checkUpgrades(
            OneBlockContent source, OneBlockPack rules, OneBlockMechanics mechanics, Set<OneBlockSymbols.Asset> produced
    ) {
        for (var upgrade : mechanics.upgrades.values()) {
            for (Price price : upgrade.prices()) {
                if (isProduced(price.asset(), rules, produced) || !upgrade.requires(price, rules.tracks.cap)) continue;
                var costs = source.require("upgrades", upgrade.id()).section("cost");
                throw error(costs, price.asset().id(), rules.preset + " 启用的升级材料没有可用产出");
            }
        }
    }

    private static void checkBuyableStates(
            OneBlockContent source, OneBlockPack rules, OneBlockMechanics mechanics, Set<OneBlockSymbols.Asset> produced
    ) {
        for (var mode : mechanics.billedModes()) {
            if (mode.currency() != null && !isProduced(mode.currency(), rules, produced)) {
                throw error(source.require("states", mode.id()).section("cost"), mode.currency().id(),
                        rules.preset + " 按块模式货币没有可用产出");
            }
        }
        for (var entry : mechanics.modifiers.entrySet()) {
            for (Price price : entry.getValue().cost()) {
                if (!isProduced(price.asset(), rules, produced)) {
                    throw error(source.require("states", entry.getKey()).section("cost"), price.asset().id(),
                            rules.preset + " 购买增益材料没有可用产出");
                }
            }
        }
    }

    private static void checkChallenges(OneBlockContent source, OneBlockPack rules, Set<OneBlockSymbols.Asset> produced) {
        for (var card : rules.expeditions.realms.values()) checkChallengePrices(source, rules, produced, card);
        for (var card : rules.expeditions.dungeons.values()) checkChallengePrices(source, rules, produced, card);
    }

    private static void checkChallengePrices(
            OneBlockContent source, OneBlockPack rules, Set<OneBlockSymbols.Asset> produced, OneBlockExpeditions.Card card
    ) {
        checkPrices(source, rules, produced, card.id(), "cost", card.price(), " 挑战门票/钥匙没有可用产出");
        if (card.boost() != null) {
            checkPrices(source, rules, produced, card.id(), "boost.cost", card.boost().cost(), " 挑战强化材料没有可用产出");
        }
    }

    private static void checkPrices(
            OneBlockContent source, OneBlockPack rules, Set<OneBlockSymbols.Asset> produced,
            String id, String field, Price[] prices, String message
    ) {
        for (Price price : prices) {
            if (!isProduced(price.asset(), rules, produced)) {
                throw error(source.require("challenges", id).section(field), price.asset().id(), rules.preset + message);
            }
        }
    }

    private static boolean isProduced(OneBlockSymbols.Asset asset, OneBlockPack rules, Set<OneBlockSymbols.Asset> produced) {
        return produced.contains(asset) || rules.guarantees.produces(asset);
    }

    private static void collect(Set<OneBlockSymbols.Asset> assets, Grant[] grants) {
        for (var grant : grants) collectOne(assets, grant);
    }

    private static void collectOne(Set<OneBlockSymbols.Asset> assets, @Nullable Grant grant) {
        if (grant == null || !grant.enabled()) return;
        if (grant.when().inputs() == 0 && !grant.when().test(new Frame(null))) return;
        if (grant.type() == Output.SPLIT) {
            collectOne(assets, grant.onTrue());
            collectOne(assets, grant.onFalse());
            return;
        }
        if (grant.asset() == null) return;
        if (grant.amount().inputs() == 0 && grant.amount().amount(new Frame(null)) == 0) return;
        assets.add(grant.asset());
    }
}
