package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSection;
import com.aether.core.math.FormulaSet.Expr;
import com.aether.core.math.SeedMath;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.Materials;
import com.aether.engine.item.YamlItemParser;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.rules.OneBlockExpressions.Frame;
import com.aether.sky.addon.oneblock.runtime.OneBlockActionHost;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.ContainerStageEntry;
import com.aether.sky.addon.oneblock.storage.OneBlockContainerVault.ContainerHandle;
import com.aether.sky.addon.oneblock.storage.OneBlockLiveProgress;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

import static com.aether.sky.addon.oneblock.pack.OneBlockContent.*;

/** Opening reserves and one-shot supply drops (events.kind = reserve | once). */
public final class OneBlockSupplies {
    private static final Logger LOG = LoggerFactory.getLogger(OneBlockSupplies.class);
    /** Internal OneBlock record {@code Reserve}. */
    public record Reserve(int slot, int first, int last, Material material, Expr<Frame> active) {
        public boolean check(OneBlockGame j, long block, boolean found) {
            if (!active.test(j.frame)) return false;
            if (block <= first || block > last || j.rank() != 0 || j.read(slot) > 0) return false;
            if (found || block == last) j.write(slot, 1);
            return !found && block == last;
        }

        public void inspect(OneBlockLiveProgress live, ContainerHandle barrel) {
            var j = live.run.game;
            if (live.minedCount() < first || live.minedCount() >= last || j.rank() != 0) return;
            boolean found = false;
            for (int i = 0; i < barrel.size(); i++) {
                ItemStack item = barrel.getItem(i);
                if (item != null && item.getType() == material) {
                    found = true;
                    break;
                }
            }
            synchronized (j.account) {
                if (!check(j, live.minedCount() + 1, found)) return;
            }
            if (barrel.insertAmount(ItemStack.of(material), 1) != 0) throw new IllegalStateException("No space in reserve");
        }
    }

    /** Internal OneBlock record {@code Bundle}. */
    public record Bundle(int weight, List<ItemSpec> items) {}
    /** Internal OneBlock record {@code Drop}. */
    public record Drop(
            String id, int slot, Role world, int rank, int start, int span, long salt,
            int total, Bundle[] bundles, YamlFxCodec.Fx fx, boolean debug, Expr<Frame> active
    ) {
        public boolean draw(OneBlockGame j, Role role, int gain) {
            if (!active.test(j.frame)) return false;
            if (j.rank() != rank || role != world || j.read(slot) != 0) return false;
            long at = start + Math.floorMod(j.entropy(salt), span);
            long progress = j.progress(role);
            if (progress < at || progress - gain >= at) return false;
            int ticket = Math.floorMod(j.entropy(salt + 1), total);
            int choice = 0;
            while ((ticket -= bundles[choice].weight) >= 0) choice++;
            j.write(slot, choice + 1);
            j.pendingDrops.add(bundles[choice]);
            if (fx.particle() != null || fx.sound() != null) j.noticeFx = fx;
            if (debug) LOG.info("[OneBlock Debug] once={} hit player={} at={} choice={}", id, j.player, at, choice);
            return true;
        }
    }

    public final Reserve[] reserves;
    private final Drop[] drops;

    public OneBlockSupplies(OneBlockContent source, OneBlockExpressions math, OneBlockPack rules) {
        var guards = new ArrayList<Reserve>();
        var awards = new ArrayList<Drop>();
        var seen = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
        source.all("events").forEach((id, y) -> {
            String kind = text(y, "kind");
            if (kind.equals("reserve")) compileReserve(id, y, math, rules, seen, guards);
            else if (kind.equals("once")) {
                var drop = compileDrop(id, y, math);
                if (math.symbols.enabled.contains("event." + id)) awards.add(drop);
            }
        });
        reserves = guards.toArray(Reserve[]::new);
        drops = awards.toArray(Drop[]::new);
    }

    private static void compileReserve(
            String id, YamlSection y, OneBlockExpressions math, OneBlockPack rules,
            it.unimi.dsi.fastutil.ints.IntOpenHashSet seen, List<Reserve> guards
    ) {
        named(y, "range", "material");
        var range = y.section("range");
        keys(range, "min", "max");
        int first = number(range, "min", 1, 1000000);
        int last = number(range, "max", first + 1, 1000000);
        String raw = text(y, "material");
        var item = Materials.match(raw);
        if (item == null) throw error(y, "material", "未知材质 " + raw);
        if (Materials.isAir(item) || org.bukkit.Bukkit.getServer() != null && !item.isItem()) {
            throw error(y, "material", "备用物资需要非空气物品");
        }
        var condition = active(math, y);
        if (rules.route.openingLength() > 0 || rules.tracks.enabled) {
            validate(rules.route, first, item, true);
            validate(rules.route, last, item, false);
        }
        if (!math.symbols.enabled.contains("event." + id) || !rules.tracks.enabled) return;
        if (!seen.add(last)) throw error(range, "max", "同一容器只能设置一个补救槽");
        guards.add(new Reserve(math.symbols.slot("event." + id), first, last, item, condition));
    }

    private static Expr<Frame> active(OneBlockExpressions math, YamlSection y) {
        return math.optional(y, "active-when", "1", OneBlockExpressions.GAME);
    }

    private static Drop compileDrop(String id, YamlSection y, OneBlockExpressions math) {
        named(y, "world", "rank", "range", "loot", "particle", "sound");
        var list = OneBlockRewards.list(y, "loot");
        var choices = new Bundle[list.size()];
        int total = 0;
        for (int i = 0; i < choices.length; i++) {
            var row = list.get(i);
            keys(row, "weight", "items");
            int weight = number(row, "weight", 1, 1000000);
            total += weight;
            choices[i] = new Bundle(weight, field(row, "items", YamlCodec.listOf(YamlItemParser.codec())));
        }
        if (total == 0) throw error(y, "loot", "缺少掉落项");
        var range = y.section("range");
        keys(range, "min", "max");
        int start = number(range, "min", 1, 1000000000);
        int end = OneBlockServices.optional(range, "max", start, 1000000000, start);
        return new Drop(
                id, math.symbols.slot("event." + id), OneBlockTracks.parseRole(y, "world"),
                number(y, "rank", 0, 10000), start, end - start + 1,
                SeedMath.mix(id.hashCode()), total, choices,
                OneBlockConfig.FX.decodeOrThrow(y), flag(y, "debug", false), active(math, y)
        );
    }

    private static void validate(OneBlockRoutes route, int at, Material item, boolean first) {
        int segment = route.openingSegment(at - 1);
        var phase = route.fixed(segment);
        int local = at - route.startOf(segment);
        for (var milestone : phase.replaceMilestones()) {
            if (!milestone.matchesStage(local)) continue;
            if (milestone.condition() != null) break;
            for (var entry : milestone.pool()) {
                if (!(entry instanceof ContainerStageEntry barrel)) throw new IllegalArgumentException("补给必须是容器 " + phase.id());
                var spec = barrel.container();
                if (first && spec.fixed().stream().noneMatch(i -> i.item().material() == item)) throw new IllegalArgumentException("缺少 " + item);
                if (!first && spec.fixed().size() + spec.rolls().max() >= spec.menuKind().size()) throw new IllegalArgumentException("补救容器已满");
            }
            return;
        }
        throw new IllegalArgumentException("Missing unconditional supply container in " + phase.id() + " at " + local);
    }

    public boolean draw(OneBlockGame j, Role role, int gain) {
        boolean any = false;
        for (var d : drops) any |= d.draw(j, role, gain);
        return any;
    }

    public static void inspect(OneBlockLiveProgress live, ContainerHandle barrel) {
        if (live.role != Role.OVERWORLD || live.run.game.vanilla()) return;
        for (var guard : live.run.game.rules.supplies.reserves) guard.inspect(live, barrel);
    }

    public static List<ItemStack> extra(OneBlockLiveProgress live, List<ItemStack> normal, OneBlockActionHost actions, Player player) {
        var pending = live.run.game.pendingDrops;
        if (pending.isEmpty()) return normal;
        List<ItemStack> result = new ArrayList<>(normal);
        for (var drop : pending) actions.appendFixed(result, drop.items(), player);
        pending.clear();
        return result;
    }
}
