package com.aether.sky.addon.oneblock.rules;

import com.aether.engine.fx.ParticleBurstSpec;
import com.aether.engine.fx.SoundSpec;
import com.aether.engine.text.MessageBundle;
import com.aether.sky.addon.oneblock.game.OneBlockCommand;
import com.aether.sky.addon.oneblock.game.OneBlockEntries;
import com.aether.sky.addon.oneblock.game.OneBlockMenus;
import com.aether.sky.addon.oneblock.pack.OneBlockComposition;
import com.aether.sky.addon.oneblock.pack.OneBlockContent;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreadConfig.SpreadConfig;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

/** A single compiled pack. All content references are resolved before publication. */
public final class OneBlockPack {
    public final String board;
    public final String storage;
    public final java.util.Set<String> missing;
    public final Map<String, OneBlockPack> boards;

    public OneBlockPack requireBoard(String id) {
        var selected = boards.get(id);
        if (selected == null) throw new IllegalArgumentException("未声明运行空间 " + id);
        return selected;
    }

    public final String preset;
    public final byte[] contract;
    public final Map<String, OneBlockEntries.Entry> entries;
    /** Internal OneBlock record {@code Pin}. */
    public record Pin(int index, int value) {}
    public final Pin[] pins;
    public final java.util.Set<String> mounts;
    public final OneBlockSymbols symbols;
    public final Map<String, String> labels;
    private final Map<String, Map<String, Component>> translations;
    public final OneBlockTracks tracks;
    public final boolean simpleMining;
    public final boolean dynamicVisibility;
    public final int maxGrants;
    public final OneBlockServices services;
    public final OneBlockServices.Gate portal;
    public final OneBlockServices.Economy economy;
    public final OneBlockServices.Market market;
    public final OneBlockServices.Visual visual;
    public final OneBlockRoutes route;
    public final OneBlockGuarantees guarantees;
    public final OneBlockExpeditions expeditions;
    public final OneBlockMechanics mechanics;
    public final OneBlockWeights weights;
    public final OneBlockSupplies supplies;
    public final OneBlockMenus menus;
    public final PhaseCatalog phases;
    public final SpreadConfig spread;
    public final @Nullable ParticleBurstSpec burst;
    public final @Nullable SoundSpec sound;
    public final List<String> commands;

    public OneBlockPack(String mode, PhaseCatalog phases, OneBlockContent source) {
        this(mode, phases, source, SpreadConfig.DISABLED);
    }

    public OneBlockPack(String mode, PhaseCatalog phases, OneBlockContent source, SpreadConfig spread) {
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
        commands = OneBlockCommand.allowed(this);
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

    public @Nullable Component translation(@Nullable Player viewer, String key) {
        var labels = translations.get(key);
        if (labels == null) return null;
        var local = labels.get(MessageBundle.locale(viewer, labels.keySet()));
        return local != null ? local : labels.values().iterator().next();
    }

    public boolean on(OneBlockServices.Kind kind) { return services.on(kind); }
}
