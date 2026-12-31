package com.aether.sky.addon.oneblock.runtime;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.StageView;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreadConfig.SpreadConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.ContainerStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.StageEntry;
import net.kyori.adventure.text.Component;
import com.aether.engine.item.CustomBlockProvider.VirtualBlockSpec;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.BlockEntry;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Lightable;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Epoch-aware cache resolving both vanilla {@link BlockData} (including lit furnace variants) and
 * registered custom blocks (e.g. CraftEngine) via {@link BlockRegistry} without hot-path lookups.
 */
@ThreadSafe
public final class OneBlockBlockCache {

    /** Pre-resolved custom block entry bound to its {@link VirtualBlockSpec}. */
    public record ResolvedCustom(BlockEntry entry, VirtualBlockSpec spec) {}

    private final @Nullable BlockRegistry blockRegistry;
    private final Function<Material, BlockData> vanillaResolver;
    private final Map<Material, BlockData> vanillaCache = new ConcurrentHashMap<>();
    private final Map<Material, BlockData> litCache = new ConcurrentHashMap<>();
    private final Map<BlockEntry, Optional<ResolvedCustom>> customCache = new ConcurrentHashMap<>();
    private volatile long seenEpoch = -1L;

    public OneBlockBlockCache(@Nullable BlockRegistry blockRegistry) {
        this(blockRegistry, Material::createBlockData);
    }

    public OneBlockBlockCache(@Nullable BlockRegistry blockRegistry, Function<Material, BlockData> vanillaResolver) {
        this.blockRegistry = blockRegistry;
        this.vanillaResolver = Objects.requireNonNull(vanillaResolver, "vanillaResolver");
    }

    public long currentEpoch() {
        return blockRegistry != null ? blockRegistry.epoch() : 0L;
    }

    public BlockData vanillaBlockData(Material material) {
        return vanillaCache.computeIfAbsent(material, vanillaResolver);
    }

    public @Nullable BlockData litBlockData(Material material) {
        if (VirtualFurnaceKind.fromMaterial(material) == null) return null;
        return litCache.computeIfAbsent(material, mat -> {
            BlockData copy = vanillaResolver.apply(mat);
            if (copy instanceof Lightable lightable) {
                lightable.setLit(true);
            }
            return copy;
        });
    }

    public @Nullable ResolvedCustom resolveCustom(BlockEntry entry) {
        if (!entry.isCustom() || blockRegistry == null) return null;
        long epoch = blockRegistry.epoch();
        if (epoch != seenEpoch) {
            customCache.clear();
            seenEpoch = epoch;
        }
        return customCache.computeIfAbsent(entry, this::loadCustom).orElse(null);
    }

    public boolean isCorrectTool(BlockEntry entry, ItemStack tool) {
        if (blockRegistry == null || entry.customBlockId() == null) return false;
        return blockRegistry.isCorrectTool(entry.customBlockId(), entry.customProperties(), tool);
    }

    public List<ItemStack> resolveDrops(
            BlockEntry entry, World world, int x, int y, int z, Player player, ItemStack tool
    ) {
        if (blockRegistry == null || entry.customBlockId() == null) return List.of();
        return blockRegistry.resolveDrops(
                entry.customBlockId(), entry.customProperties(), world, x, y, z, player, tool
        );
    }

    private Optional<ResolvedCustom> loadCustom(BlockEntry entry) {
        if (blockRegistry == null || entry.customBlockId() == null) return Optional.empty();
        VirtualBlockSpec spec = blockRegistry.resolveVirtualBlock(entry.customBlockId(), entry.customProperties());
        if (spec == null || !spec.fullCubeSolid() || spec.hardness() < 0.0F) return Optional.empty();
        return Optional.of(new ResolvedCustom(entry, spec));
    }

    public StageView view(int gen, long epoch, int stage, long minedCount, PhaseConfig phase, StageEntry primary,
                   @Nullable StageEntry overlay, BlockEntry visual, SpreadConfig spread) {
        if (primary instanceof ContainerStageEntry c) {
            ContainerSpec spec = c.container();
            return new StageView(gen, epoch, stage, minedCount, phase, primary, null, visual, null,
                    vanillaBlockData(spec.block()), litBlockData(spec.block()),
                    spec.menuKind(), spec.furnaceKind(), null, spread.ruleFor(visual), spec, spec.titleComponent());
        }
        if (visual.isCustom()) {
            ResolvedCustom resolved = resolveCustom(visual);
            BlockData data = resolved != null
                    ? resolved.spec().visualBlockData() : vanillaBlockData(Material.STONE);
            return new StageView(gen, epoch, stage, minedCount, phase, primary, overlay, visual, resolved,
                    data, null, null, null, null, spread.ruleFor(visual), null, null);
        }
        Material mat = Objects.requireNonNull(visual.vanillaMaterial(), "vanillaMaterial");
        MenuKind kind = primary instanceof BlockStageEntry b ? b.menuKind() : null;
        VirtualWorkstationKind station = primary instanceof BlockStageEntry b ? b.workstationKind() : null;
        Component title = primary instanceof BlockStageEntry b ? b.blockTitle() : null;
        return new StageView(gen, epoch, stage, minedCount, phase, primary, overlay, visual, null,
                vanillaBlockData(mat), litBlockData(mat),
                kind, VirtualFurnaceKind.fromMenuKind(kind), station, spread.ruleFor(visual), null, title);
    }
}
