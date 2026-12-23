package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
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
 * Immutable declarative item specification parsed by {@link YamlItemParser}. Unifies non-text
 * item properties into a pre-compiled MC 26.3 {@code DataComponentPatch}, supports pluggable
 * {@link ItemRegistry} sources, parameterized {@link TextParams} text, and epoch-invalidated
 * static NMS prototype copying.
 */
@ThreadSafe
public final class ItemSpec {

    private static final TagResolver[] EMPTY_RESOLVERS = new TagResolver[0];

    private record CachedPrototype(long epoch, net.minecraft.world.item.ItemStack nms) {}

    /** Compiled name, item-name, and lore text templates for an {@link ItemSpec}. */
    public record TextPart(
            @Nullable CompiledRichText name,
            @Nullable CompiledRichText itemName,
            List<CompiledRichText> lore,
            List<Component> staticLore,
            boolean hasPlaceholders,
            boolean hasParams
    ) {
        public static final TextPart EMPTY = new TextPart(null, null, List.of(), List.of(), false, false);

        public TextPart {
            lore = List.copyOf(Objects.requireNonNull(lore, "lore"));
            staticLore = List.copyOf(Objects.requireNonNull(staticLore, "staticLore"));
        }

        public boolean isDynamic() { return hasPlaceholders || hasParams; }

        public static TextPart compile(@Nullable String nameRaw, @Nullable String itemNameRaw, List<String> loreRaw) {
            CompiledRichText cName = nameRaw != null ? CompiledRichText.compile(nameRaw) : null;
            CompiledRichText cItemName = itemNameRaw != null ? CompiledRichText.compile(itemNameRaw) : null;
            boolean papi = hasPapi(cName) || hasPapi(cItemName);
            boolean params = hasParam(cName) || hasParam(cItemName);
            if (loreRaw.isEmpty()) return new TextPart(cName, cItemName, List.of(), List.of(), papi, params);
            List<CompiledRichText> rt = new ArrayList<>(loreRaw.size());
            List<Component> st = new ArrayList<>(loreRaw.size());
            for (int i = 0, n = loreRaw.size(); i < n; i++) {
                CompiledRichText line = CompiledRichText.compile(loreRaw.get(i));
                papi |= line.hasPlaceholders();
                params |= line.hasParams();
                rt.add(line);
                st.add(line.staticComponent());
            }
            return new TextPart(cName, cItemName, List.copyOf(rt), List.copyOf(st), papi, params);
        }

        private static boolean hasPapi(@Nullable CompiledRichText t) { return t != null && t.hasPlaceholders(); }
        private static boolean hasParam(@Nullable CompiledRichText t) { return t != null && t.hasParams(); }

        public @Nullable Component resolveName(
                @Nullable PlaceholderService p, @Nullable Player v, @Nullable TextParams params, TagResolver... r
        ) {
            return name == null ? null : name.render(p, v, v, params, r);
        }

        public @Nullable List<Component> resolveLore(
                @Nullable PlaceholderService p, @Nullable Player v, @Nullable TextParams params, TagResolver... r
        ) {
            if (lore.isEmpty()) return null;
            if (r.length == 0 && !hasParams && (p == null || !hasPlaceholders)) return staticLore;
            return CompiledRichText.renderLines(lore, p, v, v, params, r);
        }
    }

    private final Material material;
    private final @Nullable String customItemId;
    private final int amount;
    private final boolean explicitBase;
    private final boolean explicitAmount;
    private final TextPart text;
    private final Map<String, Object> rawComponents;
    private final List<String> removeComponents;
    private volatile NativeItemComponents.@Nullable CompiledPatch compiledPatch;
    private static final com.github.benmanes.caffeine.cache.Cache<ItemSpec, CachedPrototype> PROTOTYPES =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder().weakKeys().maximumSize(8192).build();
    private volatile @Nullable CachedPrototype staticPrototype;

    public ItemSpec(
            Material material, @Nullable String customItemId, int amount, TextPart text,
            Map<String, Object> rawComponents, List<String> removeComponents
    ) {
        this(material, customItemId, amount, true, true, text, rawComponents, removeComponents);
    }

    public ItemSpec(
            Material material, @Nullable String customItemId, int amount,
            boolean explicitBase, boolean explicitAmount, TextPart text,
            Map<String, Object> rawComponents, List<String> removeComponents
    ) {
        this.material = Objects.requireNonNull(material, "material");
        this.customItemId = customItemId;
        this.amount = Math.max(1, amount);
        this.explicitBase = explicitBase;
        this.explicitAmount = explicitAmount;
        this.text = Objects.requireNonNull(text, "text");
        this.rawComponents = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(rawComponents, "rawComponents")));
        this.removeComponents = List.copyOf(Objects.requireNonNull(removeComponents, "removeComponents"));
    }

    static ItemSpec precompiled(
            Material material, @Nullable String customItemId, int amount,
            boolean explicitBase, boolean explicitAmount, TextPart text,
            Map<String, Object> rawComponents, List<String> removeComponents,
            NativeItemComponents.CompiledPatch patch
    ) {
        ItemSpec spec = new ItemSpec(material, customItemId, amount, explicitBase, explicitAmount, text, rawComponents, removeComponents);
        spec.compiledPatch = patch;
        return spec;
    }

    public Material material() { return material; }
    public @Nullable String customItemId() { return customItemId; }
    public int amount() { return amount; }
    public boolean explicitBase() { return explicitBase; }
    public boolean explicitAmount() { return explicitAmount; }
    public boolean isAir() { return customItemId == null && material == Material.AIR; }
    public TextPart text() { return text; }
    public Map<String, Object> rawComponents() { return rawComponents; }
    public List<String> removeComponents() { return removeComponents; }
    public boolean isStaticFastPath() { return !text.isDynamic(); }

    NativeItemComponents.CompiledPatch compiledPatch() { return resolveCompiledPatch(); }

    public ItemStack build(@Nullable Player viewer, TagResolver... resolvers) {
        return build(AetherServiceHub.find(ItemRegistry.class), null, viewer, null, resolvers);
    }

    /** Materializes this spec using cached NMS prototype copying when static, or dynamic rendering inside {@link PlaceholderEvalScope}. */
    public ItemStack build(
            @Nullable ItemRegistry items, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, @Nullable TextParams params, TagResolver... resolvers
    ) {
        if (isAir()) return ItemStack.empty();
        if (!text.isDynamic() && resolvers.length == 0 && canUsePrototypeCache(items, viewer)) {
            return buildStaticPrototype(items, viewer);
        }
        if (placeholders != null && text.hasPlaceholders() && !PlaceholderEvalScope.isActive()) {
            return PlaceholderEvalScope.call(() -> buildDirect(items, placeholders, viewer, params, resolvers));
        }
        return buildDirect(items, placeholders, viewer, params, resolvers);
    }

    /** Overlays this spec onto {@code base}, exposing {@code {item.*}} parameters from {@code base}. */
    public ItemStack applyOverlay(
            ItemStack base, @Nullable ItemRegistry items, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, @Nullable TextParams params, TagResolver... resolvers
    ) {
        Objects.requireNonNull(base, "base");
        if (isAir()) return ItemStack.empty();
        @Nullable String customId = items != null ? items.identify(base) : null;
        TextParams merged = TextParams.layered(params, itemParams(base, customId));
        if (placeholders != null && text.hasPlaceholders() && !PlaceholderEvalScope.isActive()) {
            return PlaceholderEvalScope.call(() -> applyOverlayDirect(base, items, placeholders, viewer, merged, resolvers));
        }
        return applyOverlayDirect(base, items, placeholders, viewer, merged, resolvers);
    }

    /** Extracts {@code item.*} {@link TextParams} from {@code base} using Paper DataComponents. */
    public static TextParams itemParams(ItemStack base, @Nullable String customId) {
        Objects.requireNonNull(base, "base");
        return new PrototypeItemParams(base, customId != null ? customId : "");
    }

    private boolean canUsePrototypeCache(@Nullable ItemRegistry items, @Nullable Player viewer) {
        if (customItemId == null) return true;
        return items != null && (viewer == null || items.isViewerIndependent(customItemId));
    }

    private ItemStack buildStaticPrototype(@Nullable ItemRegistry items, @Nullable Player viewer) {
        long currentEpoch = (customItemId == null || items == null) ? 0L : items.epoch();
        CachedPrototype cached = staticPrototype;
        if (cached != null && cached.epoch() == currentEpoch) {
            return NativeItemComponents.copyFromNmsPrototype(cached.nms(), amount);
        }
        if (Bukkit.getServer() == null) return buildDirect(items, null, viewer, null, EMPTY_RESOLVERS);
        CachedPrototype loaded = PROTOTYPES.asMap().compute(this, (spec, old) -> {
            if (old != null && old.epoch() == currentEpoch) return old;
            var built = buildDirect(items, null, viewer, null, EMPTY_RESOLVERS);
            return new CachedPrototype(currentEpoch, NativeItemComponents.snapshotNmsPrototype(built));
        });
        staticPrototype = loaded;
        return NativeItemComponents.copyFromNmsPrototype(loaded.nms(), amount);
    }

    private ItemStack buildDirect(
            @Nullable ItemRegistry items, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, @Nullable TextParams params, TagResolver[] resolvers
    ) {
        ItemFactory factory = customItemId != null
                ? ItemFactory.ofCustom(items, customItemId, viewer, material) : ItemFactory.of(material);
        factory.amount(amount);
        return finishFactory(factory, placeholders, viewer, params, resolvers);
    }

    private ItemStack applyOverlayDirect(
            ItemStack base, @Nullable ItemRegistry items, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, TextParams params, TagResolver[] resolvers
    ) {
        ItemFactory factory;
        if (explicitBase) {
            factory = customItemId != null
                    ? ItemFactory.ofCustom(items, customItemId, viewer, material) : ItemFactory.of(material);
            factory.amount(explicitAmount ? amount : Math.max(1, base.getAmount()));
        } else {
            factory = ItemFactory.of(base);
            if (explicitAmount) factory.amount(amount);
        }
        return finishFactory(factory, placeholders, viewer, params, resolvers);
    }

    private ItemStack finishFactory(
            ItemFactory factory, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, @Nullable TextParams params, TagResolver[] resolvers
    ) {
        NativeItemComponents.CompiledPatch patch = resolveCompiledPatch();
        if (!patch.isEmpty()) factory.applyCompiledPatch(patch);
        Component name = text.resolveName(placeholders, viewer, params, resolvers);
        if (name != null) factory.name(name);
        if (text.itemName() != null) factory.itemName(text.itemName().render(placeholders, viewer, viewer, params, resolvers));
        List<Component> lore = text.resolveLore(placeholders, viewer, params, resolvers);
        if (lore != null) factory.lore(lore);
        return factory.build();
    }

    private NativeItemComponents.CompiledPatch resolveCompiledPatch() {
        NativeItemComponents.CompiledPatch cached = compiledPatch;
        if (cached != null && (!cached.hasDeferredDynamic() || !NativeItemComponents.hasFullServerRegistries())) return cached;
        if (rawComponents.isEmpty() && removeComponents.isEmpty()) {
            compiledPatch = NativeItemComponents.CompiledPatch.EMPTY;
            return NativeItemComponents.CompiledPatch.EMPTY;
        }
        NativeItemComponents.CompiledPatch fresh = NativeItemComponents.compilePatch(rawComponents, removeComponents, null, null, null);
        compiledPatch = fresh;
        return fresh;
    }

    @Override
    public String toString() {
        return "ItemSpec[material=" + material + ", amount=" + amount
                + (customItemId != null ? ", customItemId=" + customItemId : "")
                + ", components=" + rawComponents.size() + "]";
    }

    /** Resolves a compact material or provider ID once at pack compilation. */
    public static ItemSpec fromToken(String raw) {
        String id = raw.trim();
        var mat = YamlItemParser.matchMaterialAdaptive(id);
        if (mat != null && mat != Material.AIR) {
            return new ItemSpec(mat, null, 1, TextPart.EMPTY, Map.of(), List.of());
        }
        if (id.regionMatches(true, 0, "minecraft:", 0, 10) || !id.matches("[A-Za-z0-9_.-]+:[A-Za-z0-9_:./-]+")) {
            throw new IllegalArgumentException("Unknown item " + raw);
        }
        return new ItemSpec(Material.AIR, id, 1, TextPart.EMPTY, Map.of(), List.of());
    }
}
