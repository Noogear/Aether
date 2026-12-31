package com.aether.sky.addon.oneblock;

import com.aether.engine.text.MessageBundle;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.OneBlockRanges.SoundSpec;
import com.aether.sky.addon.oneblock.OneBlockSpreadConfig.SpreadConfig;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ParticleBurstSpec;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

/** A single compiled pack. All content references are resolved before publication. */
final class OneBlockPack {
    final String board;
    final String storage;
    final java.util.Set<String> missing;
    final Map<String, OneBlockPack> boards;

    OneBlockPack requireBoard(String id) {
        var selected = boards.get(id);
        if (selected == null) throw new IllegalArgumentException("未声明运行空间 " + id);
        return selected;
    }

    final String preset;
    final byte[] contract;
    final Map<String, OneBlockEntries.Entry> entries;
    record Pin(int index, int value) {}
    final Pin[] pins;
    final java.util.Set<String> mounts;
    final OneBlockSymbols symbols;
    final Map<String, String> labels;
    private final Map<String, Map<String, Component>> translations;
    final OneBlockTracks tracks;
    final boolean simpleMining;
    final boolean dynamicVisibility;
    final int maxGrants;
    final OneBlockServices services;
    final OneBlockServices.Gate portal;
    final OneBlockServices.Economy economy;
    final OneBlockServices.Market market;
    final OneBlockServices.Visual visual;
    final OneBlockRoutes route;
    final OneBlockGuarantees guarantees;
    final OneBlockExpeditions expeditions;
    final OneBlockMechanics mechanics;
    final OneBlockWeights weights;
    final OneBlockSupplies supplies;
    final OneBlockMenus menus;
    final PhaseCatalog phases;
    final SpreadConfig spread;
    final @Nullable ParticleBurstSpec burst;
    final @Nullable SoundSpec sound;
    final List<String> commands;

    OneBlockPack(String mode, PhaseCatalog phases, OneBlockContent source) {
        this(mode, phases, source, SpreadConfig.DISABLED);
    }

    OneBlockPack(String mode, PhaseCatalog phases, OneBlockContent source, SpreadConfig spread) {
        preset = mode;
        board = source.board;
        storage = source.storage.isEmpty() ? mode + "/" + board : source.storage;
        missing = java.util.Set.copyOf(source.missing);
        boards = children(source, phases, spread);
        contract = source.contract;
        mounts = source.enabledMounts();
        this.phases = phases;
        this.spread = spread;
        symbols = new OneBlockSymbols(source);
        labels = symbols.labels;
        translations = Map.copyOf(source.translations);
        validateNotices(source);
        entries = java.util.Collections.unmodifiableSortedMap(new java.util.TreeMap<>(source.entries));
        pins = pins(source);
        var math = new OneBlockExpressions(source, symbols, phases);
        tracks = new OneBlockTracks(source, math);
        services = new OneBlockServices(source, math, tracks.enabled ? tracks.cap : 0);
        dynamicVisibility = tracks.conditional() || services.conditional(OneBlockServices.Kind.GATE);
        portal = services.portal;
        economy = services.economy;
        market = services.market;
        visual = services.visual;
        route = new OneBlockRoutes(this, math, tracks.worlds);
        for (var row : source.all("worlds").values()) {
            if (!OneBlockContent.flag(row, "enabled", true) && !"cycle".equals(row.rawValue("kind"))) {
                new OneBlockRoutes(this, math, Map.of(OneBlockTracks.parseRole(row, "kind"), row));
            }
        }
        OneBlockComposition.validateAttachments(source, this, math);
        guarantees = new OneBlockGuarantees(source, math, this);
        expeditions = new OneBlockExpeditions(source, math, this);
        mechanics = new OneBlockMechanics(source, math, this);
        simpleMining = !tracks.enabled && source.all("states").isEmpty() && source.all("events").isEmpty()
                && source.all("upgrades").isEmpty() && source.all("challenges").isEmpty()
                && source.all("worlds").isEmpty();
        supplies = new OneBlockSupplies(source, math, this);
        weights = new OneBlockWeights(this, mechanics.tags);
        commands = OneBlockCommands.allowed(this);
        menus = new OneBlockMenus(source, math, this);
        burst = visual.fx.particle();
        sound = visual.fx.sound();
        maxGrants = math.maxGrants;
    }

    private Map<String, OneBlockPack> children(OneBlockContent source, PhaseCatalog phases, SpreadConfig spread) {
        var plans = new java.util.TreeMap<String, OneBlockPack>();
        plans.put(board, this);
        source.children.forEach((name, body) -> plans.put(name, new OneBlockPack(preset, phases, body, spread)));
        return java.util.Collections.unmodifiableMap(plans);
    }

    private Pin[] pins(OneBlockContent source) {
        var result = new Pin[source.pins.size()];
        for (int i = 0; i < result.length; i++) {
            var param = source.pins.get(i);
            result[i] = new Pin(~symbols.slot("asset." + param.asset()), param.value());
        }
        return result;
    }

    private void validateNotices(OneBlockContent source) {
        for (var row : source.all("events").values()) {
            if (row.contains("notice")) {
                String key = OneBlockContent.text(row, "notice");
                if (key.contains(":") && !translations.containsKey(key)) throw OneBlockContent.error(row, "notice", "缺少包内译文 " + key);
            }
        }
    }

    @Nullable Component translation(@Nullable Player viewer, String key) {
        var labels = translations.get(key);
        if (labels == null) return null;
        var local = labels.get(MessageBundle.locale(viewer, labels.keySet()));
        return local != null ? local : labels.values().iterator().next();
    }

    boolean on(OneBlockServices.Kind kind) { return services.on(kind); }
}
