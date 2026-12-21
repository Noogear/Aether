package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.text.PlaceholderService;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable declarative item specification parsed by {@link YamlItemParser}. Unifies every
 * non-text item property into a single pre-compiled MC 26.3 {@code DataComponentPatch}, supports
 * pluggable {@link ItemRegistry} sources, and caches an epoch-invalidated static NMS prototype.
 */
@ThreadSafe
public final class ItemSpec {

    private static final TagResolver[] EMPTY_RESOLVERS = new TagResolver[0];

    private record CachedPrototype(long epoch, net.minecraft.world.item.ItemStack nms) {}

    public record TextPart(
            @Nullable CompiledRichText name,
            @Nullable CompiledRichText itemName,
            List<CompiledRichText> lore,
            List<Component> staticLore,
            boolean hasPlaceholders
    ) {
        public static final TextPart EMPTY = new TextPart(null, null, List.of(), List.of(), false);

        public TextPart {
            lore = List.copyOf(Objects.requireNonNull(lore, "lore"));
            staticLore = List.copyOf(Objects.requireNonNull(staticLore, "staticLore"));
        }

        public static TextPart compile(@Nullable String nameRaw, @Nullable String itemNameRaw, List<String> loreRaw) {
            CompiledRichText compiledName = nameRaw != null ? CompiledRichText.compile(nameRaw) : null;
            CompiledRichText compiledItemName = itemNameRaw != null ? CompiledRichText.compile(itemNameRaw) : null;
            boolean hasPapi = (compiledName != null && compiledName.hasPlaceholders())
                    || (compiledItemName != null && compiledItemName.hasPlaceholders());
            if (loreRaw.isEmpty()) return new TextPart(compiledName, compiledItemName, List.of(), List.of(), hasPapi);
            List<CompiledRichText> rt = new ArrayList<>(loreRaw.size());
            List<Component> st = new ArrayList<>(loreRaw.size());
            for (int i = 0, n = loreRaw.size(); i < n; i++) {
                CompiledRichText line = CompiledRichText.compile(loreRaw.get(i));
                if (line.hasPlaceholders()) hasPapi = true;
                rt.add(line);
                st.add(line.staticComponent());
            }
            return new TextPart(compiledName, compiledItemName, List.copyOf(rt), List.copyOf(st), hasPapi);
        }

        public @Nullable Component resolveName(@Nullable PlaceholderService p, @Nullable Player v, TagResolver... r) {
            return name == null ? null : name.render(p, v, v, r);
        }

        public @Nullable List<Component> resolveLore(
                @Nullable List<Component> prefix, @Nullable PlaceholderService p, @Nullable Player v, TagResolver... r
        ) {
            if (lore.isEmpty()) return null;
            List<Component> base = (r.length == 0 && (p == null || !hasPlaceholders))
                    ? staticLore : renderLore(lore, p, v, r);
            if (prefix == null || prefix.isEmpty()) return base;
            List<Component> combined = new ArrayList<>(prefix.size() + base.size());
            combined.addAll(prefix);
            combined.addAll(base);
            return combined;
        }
    }

    private final Material material;
    private final @Nullable String customItemId;
    private final int amount;
    private final TextPart text;
    private final Map<String, Object> rawComponents;
    private final List<String> removeComponents;
    private volatile NativeItemComponents.@Nullable CompiledPatch compiledPatch;
    private volatile @Nullable CachedPrototype staticPrototype;

    public ItemSpec(
            Material material, @Nullable String customItemId, int amount, TextPart text,
            Map<String, Object> rawComponents, List<String> removeComponents
    ) {
        this.material = Objects.requireNonNull(material, "material");
        this.customItemId = customItemId;
        this.amount = Math.max(1, amount);
        this.text = Objects.requireNonNull(text, "text");
        this.rawComponents = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(rawComponents, "rawComponents")));
        this.removeComponents = List.copyOf(Objects.requireNonNull(removeComponents, "removeComponents"));
    }

    static ItemSpec precompiled(
            Material material, @Nullable String customItemId, int amount, TextPart text,
            Map<String, Object> rawComponents, List<String> removeComponents,
            NativeItemComponents.CompiledPatch patch
    ) {
        ItemSpec spec = new ItemSpec(material, customItemId, amount, text, rawComponents, removeComponents);
        spec.compiledPatch = patch;
        return spec;
    }

    public Material material() { return material; }
    public @Nullable String customItemId() { return customItemId; }
    public int amount() { return amount; }
    public TextPart text() { return text; }
    public Map<String, Object> rawComponents() { return rawComponents; }
    public List<String> removeComponents() { return removeComponents; }
    public boolean isStaticFastPath() { return !text.hasPlaceholders(); }

    NativeItemComponents.CompiledPatch compiledPatch() { return resolveCompiledPatch(); }

    public ItemStack build(@Nullable Player viewer, TagResolver... resolvers) {
        return build(AetherServiceHub.find(ItemRegistry.class), null, viewer, resolvers);
    }

    public ItemStack build(@Nullable PlaceholderService p, @Nullable Player viewer, TagResolver... resolvers) {
        return build(AetherServiceHub.find(ItemRegistry.class), p, viewer, resolvers);
    }

    /**
     * Materializes this spec using an epoch-invalidated static NMS prototype copy when eligible,
     * or resolving dynamic placeholders inside {@link PlaceholderEvalScope}.
     */
    public ItemStack build(
            @Nullable ItemRegistry items, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, TagResolver... resolvers
    ) {
        if (!text.hasPlaceholders() && resolvers.length == 0 && canUsePrototypeCache(items, viewer)) {
            return buildStaticFastPath(items, viewer);
        }
        if (placeholders != null && text.hasPlaceholders() && !PlaceholderEvalScope.isActive()) {
            return PlaceholderEvalScope.call(() -> buildDirect(items, placeholders, viewer, resolvers));
        }
        return buildDirect(items, placeholders, viewer, resolvers);
    }

    /** Overlays this spec's compiled components and text onto a clone of {@code base} (optionally appending lore). */
    public ItemStack applyOverlay(
            ItemStack base, boolean appendLore, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, TagResolver... resolvers
    ) {
        Objects.requireNonNull(base, "base");
        if (placeholders != null && text.hasPlaceholders() && !PlaceholderEvalScope.isActive()) {
            return PlaceholderEvalScope.call(() -> applyOverlayDirect(base, appendLore, placeholders, viewer, resolvers));
        }
        return applyOverlayDirect(base, appendLore, placeholders, viewer, resolvers);
    }

    private boolean canUsePrototypeCache(@Nullable ItemRegistry items, @Nullable Player viewer) {
        if (customItemId == null) return true;
        return items != null && (viewer == null || items.isViewerIndependent(customItemId));
    }

    private ItemStack buildStaticFastPath(@Nullable ItemRegistry items, @Nullable Player viewer) {
        long currentEpoch = (customItemId == null || items == null) ? 0L : items.epoch();
        CachedPrototype cached = staticPrototype;
        if (cached != null && cached.epoch() == currentEpoch) {
            return NativeItemComponents.copyFromNmsPrototype(cached.nms(), amount);
        }
        ItemStack built = buildDirect(items, null, viewer, EMPTY_RESOLVERS);
        if (Bukkit.getServer() != null) {
            staticPrototype = new CachedPrototype(currentEpoch, NativeItemComponents.snapshotNmsPrototype(built));
        }
        return built;
    }

    private ItemStack buildDirect(
            @Nullable ItemRegistry items, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, TagResolver[] resolvers
    ) {
        ItemFactory factory = customItemId != null
                ? ItemFactory.ofCustom(items, customItemId, viewer, material)
                : ItemFactory.of(material);
        factory.amount(amount);
        return finishFactory(factory, null, placeholders, viewer, resolvers);
    }

    private ItemStack applyOverlayDirect(
            ItemStack base, boolean appendLore, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, TagResolver[] resolvers
    ) {
        List<Component> existingLore = null;
        if (appendLore && !text.lore().isEmpty()) {
            ItemLore current = base.getData(DataComponentTypes.LORE);
            if (current != null) existingLore = current.lines();
        }
        return finishFactory(ItemFactory.of(base), existingLore, placeholders, viewer, resolvers);
    }

    private ItemStack finishFactory(
            ItemFactory factory, @Nullable List<Component> prefixLore,
            @Nullable PlaceholderService placeholders, @Nullable Player viewer, TagResolver[] resolvers
    ) {
        NativeItemComponents.CompiledPatch patch = resolveCompiledPatch();
        if (!patch.isEmpty()) factory.applyCompiledPatch(patch);
        applyText(factory, prefixLore, placeholders, viewer, resolvers);
        return factory.build();
    }

    private NativeItemComponents.CompiledPatch resolveCompiledPatch() {
        NativeItemComponents.CompiledPatch cached = compiledPatch;
        if (cached != null && (!cached.hasDeferredDynamic() || !NativeItemComponents.hasFullServerRegistries())) {
            return cached;
        }
        if (rawComponents.isEmpty() && removeComponents.isEmpty()) {
            compiledPatch = NativeItemComponents.CompiledPatch.EMPTY;
            return NativeItemComponents.CompiledPatch.EMPTY;
        }
        NativeItemComponents.CompiledPatch fresh =
                NativeItemComponents.compilePatch(rawComponents, removeComponents, null, null, null);
        compiledPatch = fresh;
        return fresh;
    }

    private void applyText(
            ItemFactory factory, @Nullable List<Component> prefixLore,
            @Nullable PlaceholderService placeholders, @Nullable Player viewer, TagResolver[] resolvers
    ) {
        Component name = text.resolveName(placeholders, viewer, resolvers);
        if (name != null) factory.name(name);
        if (text.itemName() != null) factory.itemName(text.itemName().render(placeholders, viewer, viewer, resolvers));
        List<Component> resolvedLore = text.resolveLore(prefixLore, placeholders, viewer, resolvers);
        if (resolvedLore != null) factory.lore(resolvedLore);
    }

    private static List<Component> renderLore(
            List<CompiledRichText> templates, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, TagResolver[] resolvers
    ) {
        List<Component> out = new ArrayList<>(templates.size());
        for (int i = 0, n = templates.size(); i < n; i++) {
            out.add(templates.get(i).render(placeholders, viewer, viewer, resolvers));
        }
        return List.copyOf(out);
    }

    @Override
    public String toString() {
        return "ItemSpec[material=" + material + ", amount=" + amount
                + (customItemId != null ? ", customItemId=" + customItemId : "")
                + ", components=" + rawComponents.size() + "]";
    }
}
