package com.aether.sky.addon.oneblock.runtime;

import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockSupplies;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreader;
import com.aether.sky.addon.oneblock.storage.OneBlockContainerVault;
import com.aether.sky.addon.oneblock.storage.OneBlockLiveProgress;
import com.aether.sky.addon.oneblock.storage.OneBlockProgressStore;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.virtualblock.VirtualBlockProvider;
import com.aether.engine.virtualblock.VirtualBlockService;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.runtime.OneBlockBlockCache.ResolvedCustom;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.Settings;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.StageView;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreadConfig.SpreadConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreadConfig.SpreadRule;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.StageEntry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.engine.ui.hud.HudArbitrator;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Per-(island, player) OneBlock virtual-block provider supporting unified stage entries
 * (blocks, multi-layout containers, mob encounters, scripted events) and priority milestones.
 */
@ThreadSafe
public final class OneBlockEngine implements VirtualBlockProvider {

    public static final String PERM_MINE = "oneblock_mine";

    /** Bundles the three hot-reloadable OneBlock config suppliers for {@link OneBlockEngine}. */
    public record ConfigSources(
            Supplier<Settings> settings,
            Supplier<OneBlockPack> rules
    ) {}

    /** Bundles per-addon runtime collaborators owned by {@link OneBlockPlugin}. */
    public record Collaborators(
            OneBlockBlockCache blockCache,
            OneBlockContainerVault vault,
            OneBlockSpreader spreader,
            OneBlockActionHost actions, HudArbitrator hud
    ) {}

    private final SkyService sky;
    private final VirtualBlockService virtualBlocks;
    private final OneBlockBlockCache blockCache;
    private final OneBlockContainerVault vault;
    private final OneBlockSpreader spreader;
    private final OneBlockActionHost actions;
    private final MessageBundle messages;
    private final ConfigSources configs;
    private final Supplier<@Nullable OneBlockProgressStore> storeSupplier;
    private final Map<UUID, List<Registration>> islandAnchors = new ConcurrentHashMap<>();
    private volatile Map<UUID, World> worlds = Map.of();
    private final OneBlockFeedback feedback;
    private final AtomicInteger configGen = new AtomicInteger(1);

    public OneBlockEngine(
            SkyService sky, VirtualBlockService virtualBlocks, Collaborators collaborators,
            MessageBundle messages, ConfigSources configs, Supplier<@Nullable OneBlockProgressStore> storeSupplier
    ) {
        this.sky = Objects.requireNonNull(sky, "sky");
        this.virtualBlocks = Objects.requireNonNull(virtualBlocks, "virtualBlocks");
        Objects.requireNonNull(collaborators, "collaborators");
        this.blockCache = Objects.requireNonNull(collaborators.blockCache(), "blockCache");
        this.vault = Objects.requireNonNull(collaborators.vault(), "vault");
        this.spreader = Objects.requireNonNull(collaborators.spreader(), "spreader");
        this.actions = Objects.requireNonNull(collaborators.actions(), "actions");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.feedback = new OneBlockFeedback(messages, collaborators.hud());
        this.configs = Objects.requireNonNull(configs, "configs");
        this.storeSupplier = Objects.requireNonNull(storeSupplier, "storeSupplier");
        onConfigReloaded();
    }

    public void onConfigReloaded() {
        configGen.incrementAndGet();
    }

    public OneBlockPack rules() { return configs.rules().get(); }

    public void syncAllIslands() {
        Map<UUID, World> active = new java.util.HashMap<>();
        for (World world : sky.worlds()) {
            active.put(world.getUID(), world);
        }
        worlds = Map.copyOf(active);
        for (Island island : sky.islands()) attachIsland(island);
    }

    public void attachIsland(Island island) {
        Map<UUID, World> current = worlds;
        if (current.isEmpty()) return;
        islandAnchors.computeIfAbsent(island.id(), id -> {
            Island.Area area = island.area();
            List<Registration> handles = new ArrayList<>(current.size());
            try {
                for (UUID world : current.keySet()) {
                    handles.add(virtualBlocks.register(world, area.anchorX(), area.baseY(), area.anchorZ(), this));
                }
                return handles;
            } catch (RuntimeException failure) {
                handles.forEach(Registration::close);
                throw failure;
            }
        });
    }

    public void detachIsland(UUID islandId) {
        List<Registration> removed = islandAnchors.remove(islandId);
        if (removed != null) removed.forEach(Registration::close);
    }

    public void detachAll() {
        for (UUID id : List.copyOf(islandAnchors.keySet())) detachIsland(id);
    }

    public static Role role(SkyService sky, World world) {
        var dimension = Objects.requireNonNull(sky.dimension(world), "Unmanaged OneBlock world");
        return switch (dimension.environment()) {
            case NORMAL -> Role.OVERWORLD;
            case NETHER -> Role.NETHER;
            case THE_END -> Role.END;
            default -> throw new IllegalArgumentException("Unsupported OneBlock world " + world.getName());
        };
    }

    public void refresh(Player player, Island island) {
        World world = player.getWorld();
        if (!worlds.containsKey(world.getUID())) return;
        var area = island.area();
        virtualBlocks.refreshBlock(player, world, area.anchorX(), area.baseY(), area.anchorZ());
        OneBlockProgressStore store = storeSupplier.get();
        OneBlockRun run = store == null ? null : store.find(island.id(), player.getUniqueId());
        if (run != null) actions.flushPrograms(player, island, run.anchor(role(sky, world)), phase(run.anchor(role(sky, world))), world);
    }

    @Override
    public @Nullable BlockData resolveMask(
            UUID worldId, int x, int y, int z, UUID viewerId, @Nullable Player viewer
    ) {
        Island island = sky.at(worldId, x, z);
        if (island == null) return null;
        int gen = configGen.get();
        long epoch = blockCache.currentEpoch();
        OneBlockProgressStore store = storeSupplier.get();
        World world = worlds.get(worldId);
        if (world == null) return null;
        Role role = role(sky, world);
        OneBlockRun run = store == null ? null : store.find(island.id(), viewerId);
        if (run == null) {
            if (role == Role.OVERWORLD) return blockCache.vanillaBlockData(Material.GRASS_BLOCK);
            if (role == Role.END || store == null || !store.rules(viewerId).tracks.open(role)) return null;
            return blockCache.vanillaBlockData(Material.NETHERRACK);
        }
        OneBlockLiveProgress live = run.anchor(role);
        if (!visible(live, store)) return null;
        StageView view = resolveCachedView(gen, epoch, island.id(), viewerId, viewer, world, x, y, z, live);
        return live.isFurnaceLit() && view.litBlockData() != null ? view.litBlockData() : view.blockData();
    }

    private boolean visible(OneBlockLiveProgress live, OneBlockProgressStore store) {
        if (!live.visible()) return false;
        return !live.gateActive() || store.ledger.gate(live.islandId(), live.run.game.rules).open();
    }

    @Override
    public boolean canBreak(World world, int x, int y, int z, Player player) {
        return canBreak(world, x, z, player);
    }

    @Override
    public @Nullable MiningProfile resolveMiningProfile(
            World world, int x, int y, int z, Player player, ItemStack tool
    ) {
        Island island = sky.at(world.getUID(), x, z);
        OneBlockProgressStore store = storeSupplier.get();
        if (island == null || store == null) return null;
        OneBlockRun run = store.find(island.id(), player.getUniqueId());
        if (run == null) return null;
        OneBlockLiveProgress live = run.anchor(role(sky, world));
        StageView view = resolveCachedView(
                configGen.get(), blockCache.currentEpoch(), island.id(), player.getUniqueId(), player, world, x, y, z, live
        );
        ResolvedCustom custom = view.customBlock();
        float speed = OneBlockPipeline.speed(run.game, live.role);
        if (custom == null) {
            if (speed == 1) return null;
            BlockData data = view.blockData();
            boolean required = data.requiresCorrectToolForDrops();
            return new MiningProfile(data, data.getMaterial().getHardness() / speed,
                    required, required && data.isPreferredTool(tool), 1);
        }
        var spec = custom.spec();
        boolean correct = blockCache.isCorrectTool(custom.entry(), tool);
        return new MiningProfile(
                spec.serverBlockData(), spec.hardness() / speed, spec.requireCorrectTool(), correct, spec.incorrectToolSpeed()
        );
    }

    @Override
    public BreakOutcome onBreak(BreakContext context) {
        Player player = context.player();
        World world = context.world();
        Island island = sky.at(world.getUID(), context.x(), context.z());
        Settings settings = configs.settings().get();
        OneBlockProgressStore store = storeSupplier.get();
        if (island == null || store == null || context.creative()) return rejected(context.brokenMask());
        OneBlockRun run = store.find(island.id(), player.getUniqueId());
        Role dimension = role(sky, world);
        if (run == null || !visible(run.anchor(dimension), store) || !run.mineable(store.rules(run.game.player), dimension)) return rejected(context.brokenMask());
        int gen = configGen.get();
        long epoch = blockCache.currentEpoch();
        OneBlockLiveProgress live = run.anchor(dimension);
        StageView before = resolveCachedView(
                gen, epoch, island.id(), player.getUniqueId(), player, world, context.x(), context.y(), context.z(), live
        );
        if (!context.brokenMask().equals(before.blockData()) && !context.brokenMask().equals(before.litBlockData())) {
            return rejected(before.blockData());
        }
        if (before.containerMenuKind() != null) {
            return handleContainerBreak(context, island, live, before, settings, gen, epoch, store);
        }
        return handleRegularBreak(context, island, live, before, settings, gen, epoch, store);
    }

    private static BreakOutcome rejected(BlockData mask) { return new BreakOutcome(mask, List.of(), false, 0, false, false, true); }

    private static @Nullable BlockData next(OneBlockLiveProgress live, StageView after) { return !live.visible() ? null : after.blockData(); }

    private BreakOutcome handleContainerBreak(
            BreakContext ctx, Island island, OneBlockLiveProgress live,
            StageView before, Settings settings, int gen, long epoch, OneBlockProgressStore store
    ) {
        Player player = ctx.player();
        OneBlockBreakSettler.trace(player, before);
        var drained = vault.drainOnBreak(player, ctx.world(), ctx.x(), ctx.y(), ctx.z(), live, before, store,
                actions.conditionTester(player, island.id(), before, ctx.world(), ctx.x(), ctx.y(), ctx.z()));
        actions.executeProgram(before.primaryEntry().onBreak(), player, island.id(),
                before.phase(), before.minedCount(), before.stage(), ctx.world(), ctx.x(), ctx.y(), ctx.z());
        StageView after = advanceVisualAndNotify(ctx, island, live, before, settings, gen, epoch);
        ContainerSpec spec = before.milestoneContainer();
        if (spec != null) {
            long seed = OneBlockProgress.stageSeed(island.id(), player.getUniqueId(), before.stage(), 0x85EBCA6B12345678L);
            actions.emitFx(ctx.world(), ctx.x(), ctx.y(), ctx.z(), spec.particle(), spec.sound(), seed);
            return new BreakOutcome(next(live, after), OneBlockSupplies.extra(live, drained.items(), actions, player), spec.dropBlock(),
                    spec.bonusExp().sample(seed) + drained.experience(), false, true, settings.privateDrops());
        }
        return new BreakOutcome(next(live, after), OneBlockSupplies.extra(live, drained.items(), actions, player), true, drained.experience(), true, true, settings.privateDrops());
    }

    private BreakOutcome handleRegularBreak(
            BreakContext ctx, Island island, OneBlockLiveProgress live,
            StageView before, Settings settings, int gen, long epoch, OneBlockProgressStore store
    ) {
        live.advanceStage();
        store.markDirty(live);
        var rewards = OneBlockBreakSettler.settle(ctx, island, before, blockCache, actions);
        StageView after = advanceVisualAndNotify(ctx, island, live, before, settings, gen, epoch);
        return new BreakOutcome(next(live, after), OneBlockSupplies.extra(live, rewards.drops(), actions, ctx.player()), rewards.includeVanillaDrops(),
                rewards.bonusExp(), rewards.includeVanillaExp(), true, settings.privateDrops());
    }

    private StageView advanceVisualAndNotify(
            BreakContext ctx, Island island, OneBlockLiveProgress live,
            StageView before, Settings settings, int gen, long epoch
    ) {
        Player player = ctx.player();
        StageView after = resolveCachedView(
                gen, epoch, island.id(), player.getUniqueId(), player, ctx.world(), ctx.x(), ctx.y(), ctx.z(), live
        );
        actions.miningEffects(ctx, live.run.game, before);
        if (!live.visible()) {
            messages.send(player, "oneblock.cleared");
            return after;
        }
        SpreadRule rule = after.spreadRule();
        if (!ctx.creative() && rule != null) {
            spreader.trySpread(ctx.world(), ctx.x(), ctx.y(), ctx.z(), rule, false);
        }
        actions.executeProgram(after.primaryEntry().onAppear(), player, island.id(), after.phase(),
                after.minedCount(), after.stage(), ctx.world(), ctx.x(), ctx.y(), ctx.z());
        feedback.after(player, settings, live.run.game.vanilla() ? null : live.run.game.rules.route, live, before, after);
        return after;
    }

    @Override
    public UseOutcome onUse(UseContext context) {
        if (context.sneaking() || context.hand() != EquipmentSlot.HAND) return UseOutcome.PASSTHROUGH;
        World world = context.world();
        Island island = sky.at(world.getUID(), context.x(), context.z());
        OneBlockProgressStore store = storeSupplier.get();
        if (island == null || store == null) return UseOutcome.PASSTHROUGH;
        Player player = context.player();
        if (!canBreak(world, context.x(), context.z(), player)) return UseOutcome.PASSTHROUGH;
        OneBlockRun run = store.find(island.id(), player.getUniqueId());
        if (run == null) return UseOutcome.CONSUMED;
        OneBlockLiveProgress live = run.anchor(role(sky, world));
        StageView current = resolveCachedView(
                configGen.get(), blockCache.currentEpoch(), island.id(), player.getUniqueId(),
                player, world, context.x(), context.y(), context.z(), live
        );
        return dispatchUse(context, island, player, world, current, live, store);
    }

    private UseOutcome dispatchUse(
            UseContext ctx, Island island, Player player, World world,
            StageView current, OneBlockLiveProgress live, OneBlockProgressStore store
    ) {
        if (current.workstationKind() != null || current.containerMenuKind() != null) {
            if (current.workstationKind() != null) {
                openWorkstation(player, world, ctx.x(), ctx.y(), ctx.z(), current, live);
            } else {
                vault.openMenu(player, world, ctx.x(), ctx.y(), ctx.z(), current, live, store,
                        actions.conditionTester(player, island.id(), current, world, ctx.x(), ctx.y(), ctx.z()),
                        lit -> virtualBlocks.refreshBlock(player, world, ctx.x(), ctx.y(), ctx.z()));
                ContainerSpec spec = current.milestoneContainer();
                if (spec != null && spec.onOpen() != null) {
                    actions.executeProgram(spec.onOpen(), player, island.id(), current.phase(),
                            current.minedCount(), current.stage(), world, ctx.x(), ctx.y(), ctx.z());
                }
            }
            return UseOutcome.CONSUMED;
        }
        SpreadRule rule = current.spreadRule();
        boolean spread = rule != null && live.run.game.rules.spread.allowBonemeal()
                && spreader.handleBonemealUse(player, world, ctx.x(), ctx.y(), ctx.z(), ctx.hand(), rule);
        return spread ? UseOutcome.CONSUMED : UseOutcome.PASSTHROUGH;
    }

    private void openWorkstation(
            Player player, World world, int x, int y, int z, StageView current, OneBlockLiveProgress live
    ) {
        VirtualWorkstationKind kind = Objects.requireNonNull(current.workstationKind(), "workstationKind");
        int openedStage = live.stage();
        Component title = current.containerTitle() != null ? current.containerTitle() : Component.empty();
        virtualBlocks.openWorkstation(player, world, x, y, z, kind, title, () -> live.stage() == openedStage);
    }

    private boolean canBreak(World world, int x, int z, Player player) {
        Island island = sky.at(world.getUID(), x, z);
        OneBlockProgressStore store = storeSupplier.get();
        if (island == null || store == null || player.getGameMode() != org.bukkit.GameMode.SURVIVAL) return false;
        UUID id = player.getUniqueId();
        if (!sky.allowed(island.id(), world, id, PERM_MINE) && !sky.bypass(player)) return false;
        Role dimension = role(sky, world);
        if (!sky.members(island.id()).contains(id)) return false;
        OneBlockRun run = store.acquire(island.id(), id);
        return run != null && visible(run.anchor(dimension), store) && run.mineable(store.rules(run.game.player), dimension);
    }

    public @Nullable OneBlockLiveProgress forWorld(OneBlockRun run, @Nullable UUID id) {
        World world = id == null ? null : worlds.get(id);
        return world == null ? null : run.anchor(role(sky, world));
    }

    public PhaseConfig phase(OneBlockLiveProgress live) {
        return live.phase();
    }

    public void forecast(Player player, Island island, OneBlockLiveProgress live) {
        if (!live.run.game.mineable(live.role)) {
            messages.send(player, "oneblock.sealed");
            return;
        }
        var preview = new OneBlockRun(live.run.game.copy()).anchor(live.role);
        preview.setProgress(live.minedCount(), live.stage());
        var area = island.area();
        for (int index = 1; index <= live.run.game.rules.visual.preview && preview.run.game.mineable(live.role); index++) {
            var view = computeStageView(configGen.get(), blockCache.currentEpoch(), island.id(), player.getUniqueId(),
                    player, player.getWorld(), area.anchorX(), area.baseY(), area.anchorZ(), preview, preview.snapshot());
            player.sendMessage(messages.render("oneblock.forecast", index, view.phase().titleComponent(),
                    Component.translatable(view.blockData().getMaterial().translationKey())));
            preview.advanceStage();
        }
    }

    private StageView resolveCachedView(
            int gen, long epoch, UUID islandId, UUID playerId, @Nullable Player player,
            @Nullable World world, int x, int y, int z, OneBlockLiveProgress live
    ) {
        long tagVer = live.run.game.tagSnapshot().version();
        StageView cached = live.cachedView(gen, epoch, tagVer);
        if (cached != null) return cached;
        var snap = live.snapshot();
        StageView next = computeStageView(gen, epoch, islandId, playerId, player, world, x, y, z, live, snap);
        live.cacheView(snap, tagVer, next);
        return next;
    }

    private StageView computeStageView(
            int gen, long epoch, UUID islandId, UUID playerId, @Nullable Player player,
            @Nullable World world, int x, int y, int z, OneBlockLiveProgress live, OneBlockLiveProgress.AnchorSnapshot snap
    ) {
        long minedCount = snap.minedCount();
        int stage = snap.stage();
        PhaseConfig phase = snap.phase();
        int local = snap.local();
        SpreadConfig spread = live.run.game.rules.spread;
        Predicate<@Nullable ConditionExpr> condTest = phase.hasConditions()
                ? actions.conditions(player, playerId, islandId, phase, minedCount, stage, world, x, y, z) : c -> true;
        UUID sequence = snap.sequence();
        StageEntry primary = OneBlockProgress.selectPrimaryEntry(sequence, playerId, local, phase, condTest, live);
        StageEntry overlay = OneBlockProgress.selectOverlayEntry(sequence, playerId, local, phase, primary, condTest);
        BlockEntry visual = OneBlockProgress.resolveVisualBlock(sequence, playerId, local, phase, primary);
        return blockCache.view(gen, epoch, stage, minedCount, phase, primary, overlay, visual, spread);
    }

}
