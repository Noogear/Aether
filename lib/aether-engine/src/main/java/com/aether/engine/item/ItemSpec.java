package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.registry.Holder;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import net.kyori.adventure.text.Component;
import com.aether.engine.text.MessageBundle;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable declarative item specification parsed by {@link YamlItemParser}. Unifies non-text
 * item properties into a pre-compiled MC 26.3 {@code DataComponentPatch}, supports pluggable
 * {@link ItemRegistry} sources, parameterized {@link TextParams} text, and holder-tracked
 * static NMS prototype copying.
 */
@ThreadSafe
public final class ItemSpec {

    private static final TagResolver[] EMPTY_RESOLVERS = new TagResolver[0];
    private static final int MAX_SPEC_CHAIN_DEPTH = 8;
    private static final String SPEC_PREFIX = ItemRegistry.SPEC_NAMESPACE + ":";
    private static final int FLAG_EXPLICIT_BASE = 1;
    private static final int FLAG_EXPLICIT_AMOUNT = 2;

    private record CachedPrototype(
            @Nullable ItemRegistry registry,
            @Nullable Holder<ItemSpec>[] specChain,
            @Nullable ItemSpec[] specTargets,
            long providerEpoch,
            net.minecraft.world.item.ItemStack nms
    ) {
        boolean matches(@Nullable ItemRegistry items) {
            if (registry != items) {
                return false;
            }
            if (items != null && providerEpoch != items.providerEpoch()) {
                return false;
            }
            if (specChain == null || specTargets == null) {
                return true;
            }
            for (int i = 0; i < specChain.length; i++) {
                if (specChain[i].valueOrNull() != specTargets[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Compiled name, item-name, and lore text templates for an {@link ItemSpec}. */
    public record TextPart(
            @Nullable CompiledRichText name,
            @Nullable CompiledRichText itemName,
            List<CompiledRichText> lore,
            List<Component> staticLore,
            boolean hasPlaceholders,
            boolean hasParams,
            boolean localized
    ) {
        public static final TextPart EMPTY = new TextPart(null, null, List.of(), List.of(), false, false, false);

        public TextPart {
            lore = List.copyOf(Objects.requireNonNull(lore, "lore"));
            staticLore = List.copyOf(Objects.requireNonNull(staticLore, "staticLore"));
        }

        public boolean isDynamic() { return hasPlaceholders || hasParams || localized; }

        public static TextPart compile(@Nullable String nameRaw, @Nullable String itemNameRaw, List<String> loreRaw) {
            CompiledRichText cName = nameRaw != null ? CompiledRichText.compile(nameRaw) : null;
            CompiledRichText cItemName = itemNameRaw != null ? CompiledRichText.compile(itemNameRaw) : null;
            boolean papi = hasPapi(cName) || hasPapi(cItemName);
            boolean params = hasParam(cName) || hasParam(cItemName);
            boolean translated = (cName != null && MessageBundle.hasTranslation(cName.staticComponent()))
                    || (cItemName != null && MessageBundle.hasTranslation(cItemName.staticComponent()));
            if (loreRaw.isEmpty()) return new TextPart(cName, cItemName, List.of(), List.of(), papi, params, translated);
            List<CompiledRichText> rt = new ArrayList<>(loreRaw.size());
            List<Component> st = new ArrayList<>(loreRaw.size());
            for (int i = 0, n = loreRaw.size(); i < n; i++) {
                CompiledRichText line = CompiledRichText.compile(loreRaw.get(i));
                papi |= line.hasPlaceholders();
                params |= line.hasParams();
                translated |= MessageBundle.hasTranslation(line.staticComponent());
                rt.add(line);
                st.add(line.staticComponent());
            }
            return new TextPart(cName, cItemName, rt, st, papi, params, translated);
        }

        private static boolean hasPapi(@Nullable CompiledRichText t) { return t != null && t.hasPlaceholders(); }
        private static boolean hasParam(@Nullable CompiledRichText t) { return t != null && t.hasParams(); }

        public @Nullable Component resolveName(
                @Nullable PlaceholderService p, @Nullable Player v, @Nullable TextParams params, TagResolver... r
        ) {
            return name == null ? null : localize(name.render(p, v, v, params, r), v);
        }

        // Paper skips server-side translation when serializing item components.
        private static Component localize(Component value, @Nullable Player viewer) {
            return viewer != null && MessageBundle.hasTranslation(value) ? MessageBundle.localized(viewer, value) : value;
        }

        public @Nullable List<Component> resolveLore(
                @Nullable PlaceholderService p, @Nullable Player v, @Nullable TextParams params, TagResolver... r
        ) {
            if (lore.isEmpty()) return null;
            var lines = r.length == 0 && !hasParams && (p == null || !hasPlaceholders)
                    ? staticLore : CompiledRichText.renderLines(lore, p, v, v, params, r);
            if (v == null || (!localized && !hasParams && r.length == 0)) return lines;
            var result = new ArrayList<Component>(lines.size());
            for (Component line : lines) result.add(localize(line, v));
            return result;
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
        this(
                Objects.requireNonNull(material, "material"),
                normalizeCustomItemId(customItemId),
                requirePositiveAmount(amount),
                packFlags(explicitBase, explicitAmount),
                Objects.requireNonNull(text, "text"),
                freezeRawComponents(Objects.requireNonNull(rawComponents, "rawComponents")),
                List.copyOf(Objects.requireNonNull(removeComponents, "removeComponents"))
        );
    }

    private ItemSpec(
            Material material, @Nullable String customItemId, int amount, int flags,
            TextPart text, Map<String, Object> rawComponents, List<String> removeComponents
    ) {
        this.material = material;
        this.customItemId = customItemId;
        this.amount = amount;
        this.explicitBase = (flags & FLAG_EXPLICIT_BASE) != 0;
        this.explicitAmount = (flags & FLAG_EXPLICIT_AMOUNT) != 0;
        this.text = text;
        this.rawComponents = rawComponents;
        this.removeComponents = removeComponents;
    }

    static ItemSpec fromParsed(
            Material material, @Nullable String customItemId, int amount,
            boolean explicitBase, boolean explicitAmount, TextPart text,
            Map<String, Object> rawComponents, List<String> removeComponents
    ) {
        Map<String, Object> frozen = rawComponents.isEmpty() ? Map.of() : Collections.unmodifiableMap(rawComponents);
        return new ItemSpec(material, customItemId, amount, packFlags(explicitBase, explicitAmount), text, frozen, removeComponents);
    }

    static ItemSpec precompiled(
            Material material, @Nullable String customItemId, int amount,
            boolean explicitBase, boolean explicitAmount, TextPart text,
            Map<String, Object> rawComponents, List<String> removeComponents,
            NativeItemComponents.CompiledPatch patch
    ) {
        ItemSpec spec = fromParsed(material, customItemId, amount, explicitBase, explicitAmount, text, rawComponents, removeComponents);
        spec.compiledPatch = patch;
        return spec;
    }

    static @Nullable String normalizeCustomItemId(@Nullable String raw) {
        if (raw == null) return null;
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) return null;
        int sep = BlockRegistry.separator(trimmed);
        if (sep < 0) return trimmed.toLowerCase(Locale.ROOT);
        return trimmed.substring(0, sep).strip().toLowerCase(Locale.ROOT)
                + ":" + trimmed.substring(sep + 1).strip().toLowerCase(Locale.ROOT);
    }

    private static int requirePositiveAmount(int amount) {
        if (amount < 1) throw new IllegalArgumentException("ItemSpec amount must be >= 1: " + amount);
        return amount;
    }

    private static int packFlags(boolean explicitBase, boolean explicitAmount) {
        return (explicitBase ? FLAG_EXPLICIT_BASE : 0) | (explicitAmount ? FLAG_EXPLICIT_AMOUNT : 0);
    }

    private static Map<String, Object> freezeRawComponents(Map<String, Object> raw) {
        return raw.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(raw));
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

    /** Materializes the bound spec inside {@code holder}, returning {@code null} when unbound. */
    public static @Nullable ItemStack build(
            Holder<ItemSpec> holder, @Nullable ItemRegistry items, @Nullable PlaceholderService placeholders,
            @Nullable Player viewer, @Nullable TextParams params, TagResolver... resolvers
    ) {
        Objects.requireNonNull(holder, "holder");
        ItemSpec spec = holder.valueOrNull();
        return spec != null ? spec.build(items, placeholders, viewer, params, resolvers) : null;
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
        TextParams merged = TextParams.layered(params, itemParams(base, customId, items));
        if (placeholders != null && text.hasPlaceholders() && !PlaceholderEvalScope.isActive()) {
            return PlaceholderEvalScope.call(() -> applyOverlayDirect(base, items, placeholders, viewer, merged, resolvers));
        }
        return applyOverlayDirect(base, items, placeholders, viewer, merged, resolvers);
    }

    /** Extracts {@code item.*} {@link TextParams} from {@code base} using Paper DataComponents. */
    public static TextParams itemParams(ItemStack base, @Nullable String customId) {
        return itemParams(base, customId, AetherServiceHub.find(ItemRegistry.class));
    }

    /** Extracts {@code item.*} {@link TextParams} (including {@code item.sprite}) with explicit {@code items}. */
    public static TextParams itemParams(ItemStack base, @Nullable String customId, @Nullable ItemRegistry items) {
        Objects.requireNonNull(base, "base");
        return new PrototypeItemParams(base, customId != null ? customId : "", items);
    }

    private boolean canUsePrototypeCache(@Nullable ItemRegistry items, @Nullable Player viewer) {
        if (customItemId == null) return true;
        return items != null && (viewer == null || items.isViewerIndependentCanonical(customItemId));
    }

    private ItemStack buildStaticPrototype(@Nullable ItemRegistry items, @Nullable Player viewer) {
        @Nullable ItemRegistry cacheReg = customItemId == null ? null : items;
        CachedPrototype cached = staticPrototype;
        if (cached != null && cached.matches(cacheReg)) {
            return NativeItemComponents.copyFromNmsPrototype(cached.nms(), amount);
        }
        if (Bukkit.getServer() == null) {
            return buildDirect(items, null, viewer, null, EMPTY_RESOLVERS);
        }
        ItemStack built = buildDirect(items, null, viewer, null, EMPTY_RESOLVERS);
        CachedPrototype fresh = capturePrototype(cacheReg, built);
        staticPrototype = fresh;
        return NativeItemComponents.copyFromNmsPrototype(fresh.nms(), amount);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private CachedPrototype capturePrototype(@Nullable ItemRegistry items, ItemStack built) {
        long provEpoch = items == null ? 0L : items.providerEpoch();
        if (customItemId == null || items == null) {
            return new CachedPrototype(items, null, null, provEpoch, NativeItemComponents.snapshotNmsPrototype(built));
        }
        List<Holder<ItemSpec>> chain = null;
        List<ItemSpec> targets = null;
        String currentId = customItemId;
        for (int depth = 0; depth < MAX_SPEC_CHAIN_DEPTH && currentId != null; depth++) {
            Holder<ItemSpec> ref = resolveDirectSpecHolder(items, currentId);
            if (ref == null) {
                break;
            }
            if (chain == null) {
                chain = new ArrayList<>(2);
                targets = new ArrayList<>(2);
            }
            ItemSpec target = ref.valueOrNull();
            chain.add(ref);
            targets.add(target);
            currentId = target != null ? target.customItemId() : null;
        }
        Holder<ItemSpec>[] chainArr = chain == null ? null : chain.toArray(new Holder[0]);
        ItemSpec[] targetArr = targets == null ? null : targets.toArray(new ItemSpec[0]);
        return new CachedPrototype(items, chainArr, targetArr, provEpoch, NativeItemComponents.snapshotNmsPrototype(built));
    }

    private static @Nullable Holder<ItemSpec> resolveDirectSpecHolder(ItemRegistry items, String id) {
        if (id.length() <= SPEC_PREFIX.length() || !id.startsWith(SPEC_PREFIX)) {
            return null;
        }
        return items.specHolder(id.substring(SPEC_PREFIX.length()));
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
            factory.amount(explicitAmount ? amount : (base.isEmpty() ? 1 : base.getAmount()));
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
        if (text.itemName() != null) {
            factory.itemName(TextPart.localize(text.itemName().render(placeholders, viewer, viewer, params, resolvers), viewer));
        }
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
        ConfigDiagnostics diag = new ConfigDiagnostics();
        NativeItemComponents.CompiledPatch fresh =
                NativeItemComponents.compilePatch(rawComponents, removeComponents, diag, null, null);
        diag.throwIfErrors("ItemSpec.resolveCompiledPatch");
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
        String id = raw.strip();
        var mat = YamlItemParser.matchMaterialAdaptive(id);
        if (mat != null && mat != Material.AIR) {
            return new ItemSpec(mat, null, 1, FLAG_EXPLICIT_BASE | FLAG_EXPLICIT_AMOUNT, TextPart.EMPTY, Map.of(), List.of());
        }
        if (id.regionMatches(true, 0, "minecraft:", 0, 10) || !id.matches("[A-Za-z0-9_.-]+:[A-Za-z0-9_:./-]+")) {
            throw new IllegalArgumentException("Unknown item " + raw);
        }
        return new ItemSpec(Material.AIR, id.toLowerCase(Locale.ROOT), 1,
                FLAG_EXPLICIT_BASE | FLAG_EXPLICIT_AMOUNT, TextPart.EMPTY, Map.of(), List.of());
    }
}
