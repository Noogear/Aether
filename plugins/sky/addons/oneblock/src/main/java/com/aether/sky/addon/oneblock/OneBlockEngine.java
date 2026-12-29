package com.aether.sky.addon.oneblock;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualBlockProvider;
import com.aether.engine.virtualblock.VirtualBlockService;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.OneBlockBlockCache.ResolvedCustom;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.OneBlockConfig.Settings;
import com.aether.sky.addon.oneblock.OneBlockProgress.StageView;
import com.aether.sky.addon.oneblock.OneBlockSpreadConfig.SpreadConfig;
import com.aether.sky.addon.oneblock.OneBlockSpreadConfig.SpreadRule;
import com.aether.sky.addon.oneblock.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ContainerStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.StageEntry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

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
final class OneBlockEngine implements VirtualBlockProvider {

    static final String PERM_MINE = "oneblock_mine";

    /** Bundles the three hot-reloadable OneBlock config suppliers for {@link OneBlockEngine}. */
    record ConfigSources(
            Supplier<Settings> settings,
            Supplier<PhaseCatalog> phases,
            Supplier<SpreadConfig> spread
    ) {}

    /** Bundles per-addon runtime collaborators owned by {@link OneBlockPlugin}. */
    record Collaborators(
            OneBlockBlockCache blockCache,
            OneBlockContainerVault vault,
            OneBlockSpreader spreader,
            OneBlockActionHost actions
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
    private final Map<UUID, Registration> islandAnchors = new ConcurrentHashMap<>();
    private final AtomicInteger configGen = new AtomicInteger(1);
    private volatile @Nullable World cachedPrimaryWorld;

    OneBlockEngine(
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
        this.configs = Objects.requireNonNull(configs, "configs");
        this.storeSupplier = Objects.requireNonNull(storeSupplier, "storeSupplier");
    }

    void onConfigReloaded() { configGen.incrementAndGet(); }

    void syncAllIslands() {
        World primary = resolvePrimaryWorld();
        if (primary == null) return;
        UUID worldId = primary.getUID();
        for (Island island : sky.islands()) attachIsland(worldId, island);
    }

    void attachIsland(Island island) {
        World primary = resolvePrimaryWorld();
        if (primary != null) attachIsland(primary.getUID(), island);
    }

    private void attachIsland(UUID worldId, Island island) {
        Island.Area area = island.area();
        Registration reg = virtualBlocks.register(worldId, area.anchorX(), area.baseY(), area.anchorZ(), this);
        Registration prev = islandAnchors.put(island.id(), reg);
        if (prev != null) prev.close();
    }

    void detachIsland(UUID islandId) {
        Registration removed = islandAnchors.remove(islandId);
        if (removed != null) removed.close();
    }

    void detachAll() {
        for (UUID id : List.copyOf(islandAnchors.keySet())) detachIsland(id);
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
        OneBlockLiveProgress live = store == null ? null : store.findLive(island.id(), viewerId);
        World world = viewer != null ? viewer.getWorld() : cachedPrimaryWorld;
        if (live != null) {
            StageView view = resolveCachedView(gen, epoch, island.id(), viewerId, viewer, world, x, y, z, live);
            return live.isFurnaceLit() && view.litBlockData() != null ? view.litBlockData() : view.blockData();
        }
        return computeStageView(gen, epoch, island.id(), viewerId, viewer, world, x, y, z, 0L, 0).blockData();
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
        OneBlockLiveProgress live = store.findLive(island.id(), player.getUniqueId());
        if (live == null) return null;
        StageView view = resolveCachedView(
                configGen.get(), blockCache.currentEpoch(), island.id(), player.getUniqueId(), player, world, x, y, z, live
        );
        ResolvedCustom custom = view.customBlock();
        if (custom == null) return null;
        var spec = custom.spec();
        boolean correct = blockCache.isCorrectTool(custom.entry(), tool);
        return new MiningProfile(
                spec.serverBlockData(), spec.hardness(), spec.requireCorrectTool(), correct, spec.incorrectToolSpeed()
        );
    }

    @Override
    public BreakOutcome onBreak(BreakContext context) {
        Player player = context.player();
        World world = context.world();
        Island island = sky.at(world.getUID(), context.x(), context.z());
        Settings settings = configs.settings().get();
        OneBlockProgressStore store = storeSupplier.get();
        if (island == null || store == null) {
            return BreakOutcome.vanilla(context.brokenMask(), settings.privateDrops());
        }
        int gen = configGen.get();
        long epoch = blockCache.currentEpoch();
        OneBlockLiveProgress live = store.getOrCreateLive(island.id(), player.getUniqueId());
        StageView before = resolveCachedView(
                gen, epoch, island.id(), player.getUniqueId(), player, world, context.x(), context.y(), context.z(), live
        );
        if (before.containerMenuKind() != null) {
            return handleContainerBreak(context, island, live, before, settings, gen, epoch, store);
        }
        return handleRegularBreak(context, island, live, before, settings, gen, epoch, store);
    }

    private BreakOutcome handleContainerBreak(
            BreakContext ctx, Island island, OneBlockLiveProgress live,
            StageView before, Settings settings, int gen, long epoch, OneBlockProgressStore store
    ) {
        Player player = ctx.player();
        OneBlockContainerVault.DrainResult drained = vault.drainOnBreak(
                player, ctx.world(), ctx.x(), ctx.y(), ctx.z(), live, before, store
        );
        actions.executeProgram(before.primaryEntry().onBreak(), player, island.id(),
                before.phase(), before.minedCount(), before.stage(), ctx.world(), ctx.x(), ctx.y(), ctx.z());
        StageView after = advanceVisualAndNotify(ctx, island, live, before, settings, gen, epoch);
        ContainerSpec spec = before.milestoneContainer();
        if (spec != null) {
            return new BreakOutcome(after.blockData(), drained.items(), spec.dropBlock(),
                    spec.bonusExp() + drained.experience(), false, true, settings.privateDrops());
        }
        return new BreakOutcome(after.blockData(), drained.items(), true, drained.experience(), true, true, settings.privateDrops());
    }

    private BreakOutcome handleRegularBreak(
            BreakContext ctx, Island island, OneBlockLiveProgress live,
            StageView before, Settings settings, int gen, long epoch, OneBlockProgressStore store
    ) {
        live.advanceStage();
        store.markDirty(live);
        var rewards = OneBlockBreakSettler.settle(ctx, island, before, blockCache, actions);
        StageView after = advanceVisualAndNotify(ctx, island, live, before, settings, gen, epoch);
        return new BreakOutcome(after.blockData(), rewards.drops(), rewards.includeVanillaDrops(),
                rewards.bonusExp(), rewards.includeVanillaExp(), true, settings.privateDrops());
    }

    private StageView advanceVisualAndNotify(
            BreakContext ctx, Island island, OneBlockLiveProgress live,
            StageView before, Settings settings, int gen, long epoch
    ) {
        Player player = ctx.player();
        StageView after = computeAndCacheView(
                gen, epoch, island.id(), player.getUniqueId(), player, ctx.world(), ctx.x(), ctx.y(), ctx.z(), live
        );
        SpreadRule rule = after.spreadRule();
        if (!ctx.creative() && rule != null) {
            spreader.trySpread(ctx.world(), ctx.x(), ctx.y(), ctx.z(), rule, false);
        }
        actions.executeProgram(after.primaryEntry().onAppear(), player, island.id(), after.phase(),
                after.minedCount(), after.stage(), ctx.world(), ctx.x(), ctx.y(), ctx.z());
        OneBlockProgress.notifyProgress(messages, configs.phases().get(), settings, player, before.phase(), after);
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
        OneBlockLiveProgress live = store.getOrCreateLive(island.id(), player.getUniqueId());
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
            if (!canBreak(world, ctx.x(), ctx.z(), player)) {
                messages.send(player, "oneblock.no-permission");
                return UseOutcome.CONSUMED;
            }
            if (current.workstationKind() != null) {
                openWorkstation(player, world, ctx.x(), ctx.y(), ctx.z(), current, live);
            } else {
                vault.openMenu(player, world, ctx.x(), ctx.y(), ctx.z(), current, live, store,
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
        if (rule != null && configs.spread().get().allowBonemeal() && canBreak(world, ctx.x(), ctx.z(), player)
                && spreader.handleBonemealUse(player, world, ctx.x(), ctx.y(), ctx.z(), ctx.hand(), rule)) {
            return UseOutcome.CONSUMED;
        }
        return UseOutcome.PASSTHROUGH;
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
        if (island == null) return false;
        return sky.bypass(player) || sky.allowed(island.id(), world, player.getUniqueId(), PERM_MINE);
    }

    private StageView resolveCachedView(
            int gen, long epoch, UUID islandId, UUID playerId, @Nullable Player player,
            @Nullable World world, int x, int y, int z, OneBlockLiveProgress live
    ) {
        StageView cached = live.cachedView(gen, epoch);
        return cached != null ? cached : computeAndCacheView(gen, epoch, islandId, playerId, player, world, x, y, z, live);
    }

    private StageView computeAndCacheView(
            int gen, long epoch, UUID islandId, UUID playerId, @Nullable Player player,
            @Nullable World world, int x, int y, int z, OneBlockLiveProgress live
    ) {
        StageView next = computeStageView(gen, epoch, islandId, playerId, player, world, x, y, z, live.minedCount(), live.stage());
        live.cacheView(next);
        return next;
    }

    StageView computeStageView(
            int gen, long epoch, UUID islandId, UUID playerId, @Nullable Player player,
            @Nullable World world, int x, int y, int z, long minedCount, int stage
    ) {
        PhaseConfig phase = configs.phases().get().phaseForMined(minedCount);
        SpreadConfig spread = configs.spread().get();
        Predicate<@Nullable ConditionExpr> condTest = c ->
                actions.testCondition(c, player, playerId, islandId, phase, minedCount, stage, world, x, y, z);
        StageEntry primary = OneBlockProgress.selectPrimaryEntry(islandId, playerId, stage, phase, condTest);
        StageEntry overlay = OneBlockProgress.selectOverlayEntry(islandId, playerId, stage, phase, primary, condTest);
        BlockEntry visual = OneBlockProgress.resolveVisualBlock(islandId, playerId, stage, phase, primary);
        if (primary instanceof ContainerStageEntry c) {
            ContainerSpec spec = c.container();
            return new StageView(gen, epoch, stage, minedCount, phase, primary, null, visual, null,
                    blockCache.vanillaBlockData(spec.block()), blockCache.litBlockData(spec.block()),
                    spec.menuKind(), spec.furnaceKind(), null, spread.ruleFor(visual), spec, spec.titleComponent());
        }
        if (visual.isCustom()) {
            ResolvedCustom resolved = blockCache.resolveCustom(visual);
            BlockData data = resolved != null
                    ? resolved.spec().visualBlockData() : blockCache.vanillaBlockData(Material.STONE);
            return new StageView(gen, epoch, stage, minedCount, phase, primary, overlay, visual, resolved,
                    data, null, null, null, null, spread.ruleFor(visual), null, null);
        }
        Material mat = Objects.requireNonNull(visual.vanillaMaterial(), "vanillaMaterial");
        MenuKind kind = primary instanceof BlockStageEntry b ? b.menuKind() : null;
        VirtualWorkstationKind station = primary instanceof BlockStageEntry b ? b.workstationKind() : null;
        Component title = primary instanceof BlockStageEntry b ? b.blockTitle() : null;
        return new StageView(gen, epoch, stage, minedCount, phase, primary, overlay, visual, null,
                blockCache.vanillaBlockData(mat), blockCache.litBlockData(mat),
                kind, VirtualFurnaceKind.fromMenuKind(kind), station, spread.ruleFor(visual), null, title);
    }

    @Nullable World resolvePrimaryWorld() {
        World cached = cachedPrimaryWorld;
        if (cached != null) return cached;
        String key = sky.primaryWorld();
        for (World world : sky.worlds()) {
            if (world.getName().equals(key)) {
                cachedPrimaryWorld = world;
                return world;
            }
        }
        return null;
    }
}
