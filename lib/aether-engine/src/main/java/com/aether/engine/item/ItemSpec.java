package com.aether.engine.item;

import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.text.PlaceholderService;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.Registry;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemRarity;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable declarative item specification parsed by {@link YamlItemParser} with pre-compiled
 * {@link CompiledRichText} text and zero-{@code ItemMeta} materialization
 * via {@link ItemFactory}.
 */
public record ItemSpec(
        Material material,
        @Nullable String craftEngineId,
        int amount,
        TextPart text,
        VisualPart visual,
        MechanicsPart mechanics
) {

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

        public static TextPart compile(
                @Nullable String nameRaw, @Nullable String itemNameRaw, List<String> loreRaw
        ) {
            CompiledRichText compiledName = nameRaw != null ? CompiledRichText.compile(nameRaw) : null;
            CompiledRichText compiledItemName = itemNameRaw != null ? CompiledRichText.compile(itemNameRaw) : null;
            boolean hasPapi = (compiledName != null && compiledName.hasPlaceholders())
                    || (compiledItemName != null && compiledItemName.hasPlaceholders());
            List<CompiledRichText> compiledLore;
            List<Component> preRenderedLore;
            if (loreRaw.isEmpty()) {
                compiledLore = List.of();
                preRenderedLore = List.of();
            } else {
                List<CompiledRichText> rt = new ArrayList<>(loreRaw.size());
                List<Component> st = new ArrayList<>(loreRaw.size());
                for (int i = 0, n = loreRaw.size(); i < n; i++) {
                    CompiledRichText line = CompiledRichText.compile(loreRaw.get(i));
                    if (line.hasPlaceholders()) hasPapi = true;
                    rt.add(line);
                    st.add(line.staticComponent());
                }
                compiledLore = List.copyOf(rt);
                preRenderedLore = List.copyOf(st);
            }
            return new TextPart(compiledName, compiledItemName, compiledLore, preRenderedLore, hasPapi);
        }
    }

    public record CustomModelSpec(float[] floats, boolean[] flags, List<String> strings) {
        public CustomModelSpec {
            floats = Objects.requireNonNull(floats, "floats").clone();
            flags = Objects.requireNonNull(flags, "flags").clone();
            strings = List.copyOf(Objects.requireNonNull(strings, "strings"));
        }

        public boolean isEmpty() {
            return floats.length == 0 && flags.length == 0 && strings.isEmpty();
        }
    }

    public record VisualPart(
            @Nullable Key itemModel,
            @Nullable Key tooltipStyle,
            boolean hideTooltip,
            @Nullable Boolean glint,
            @Nullable ItemRarity rarity,
            @Nullable Color dyedColor,
            @Nullable CustomModelSpec customModelData,
            @Nullable String skullTexture
    ) {
        public static final VisualPart EMPTY = new VisualPart(null, null, false, null, null, null, null, null);
    }

    public record MechanicsPart(
            @Nullable Integer maxStackSize,
            @Nullable Integer damage,
            @Nullable Integer maxDamage,
            boolean unbreakable,
            Map<Key, Integer> enchantments,
            float cooldownSeconds,
            @Nullable Key cooldownGroup
    ) {
        public static final MechanicsPart EMPTY = new MechanicsPart(null, null, null, false, Map.of(), 0.0F, null);

        public MechanicsPart {
            enchantments = Map.copyOf(Objects.requireNonNull(enchantments, "enchantments"));
        }
    }

    public ItemSpec {
        Objects.requireNonNull(material, "material");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(visual, "visual");
        Objects.requireNonNull(mechanics, "mechanics");
        amount = Math.max(1, amount);
    }

    /** Materializes this specification into a fresh Paper 26.3 {@link ItemStack} via {@link ItemFactory}. */
    public ItemStack build(@Nullable Player viewer, TagResolver... resolvers) {
        return build(null, viewer, resolvers);
    }

    /**
     * Materializes this specification resolving {@code %...%} via pre-compiled {@link CompiledRichText}
     * inside an automatic {@link PlaceholderEvalScope} when dynamic placeholders are present.
     */
    public ItemStack build(
            @Nullable PlaceholderService placeholders, @Nullable Player viewer, TagResolver... resolvers
    ) {
        if (placeholders != null && text.hasPlaceholders() && !PlaceholderEvalScope.isActive()) {
            return PlaceholderEvalScope.call(() -> buildDirect(placeholders, viewer, resolvers));
        }
        return buildDirect(placeholders, viewer, resolvers);
    }

    private ItemStack buildDirect(
            @Nullable PlaceholderService placeholders, @Nullable Player viewer, TagResolver[] resolvers
    ) {
        ItemFactory factory = craftEngineId != null
                ? ItemFactory.ofCraftEngine(craftEngineId, viewer, material)
                : ItemFactory.of(material);
        factory.amount(amount);
        applyText(factory, placeholders, viewer, resolvers);
        applyVisual(factory);
        applyMechanics(factory);
        return factory.build();
    }

    private void applyText(
            ItemFactory factory, @Nullable PlaceholderService placeholders, @Nullable Player viewer,
            TagResolver[] resolvers
    ) {
        if (text.name() != null) factory.name(text.name().render(placeholders, viewer, viewer, resolvers));
        if (text.itemName() != null) factory.itemName(text.itemName().render(placeholders, viewer, viewer, resolvers));
        if (!text.lore().isEmpty()) {
            boolean staticHit = resolvers.length == 0 && (placeholders == null || !text.hasPlaceholders());
            factory.lore(staticHit ? text.staticLore() : renderLore(text.lore(), placeholders, viewer, resolvers));
        }
    }

    private void applyVisual(ItemFactory factory) {
        if (visual.itemModel() != null) factory.itemModel(visual.itemModel());
        if (visual.tooltipStyle() != null) factory.tooltipStyle(visual.tooltipStyle());
        if (visual.hideTooltip()) factory.hideTooltip(true);
        if (visual.glint() != null) factory.glint(visual.glint());
        if (visual.rarity() != null) factory.rarity(visual.rarity());
        if (visual.dyedColor() != null) factory.dyedColor(visual.dyedColor());
        if (visual.customModelData() != null) applyCustomModelData(factory, visual.customModelData());
        if (visual.skullTexture() != null) factory.skullProfile(null, null, visual.skullTexture());
    }

    private static void applyCustomModelData(ItemFactory factory, CustomModelSpec cmd) {
        if (cmd.isEmpty()) return;
        factory.customModelData(b -> {
            for (float f : cmd.floats()) b.addFloat(f);
            for (boolean flag : cmd.flags()) b.addFlag(flag);
            if (!cmd.strings().isEmpty()) b.addStrings(cmd.strings());
        });
    }

    private void applyMechanics(ItemFactory factory) {
        if (mechanics.maxStackSize() != null) factory.maxStackSize(mechanics.maxStackSize());
        if (mechanics.maxDamage() != null) factory.maxDamage(mechanics.maxDamage());
        if (mechanics.damage() != null) factory.damage(mechanics.damage());
        if (mechanics.unbreakable()) factory.unbreakable(true);
        if (!mechanics.enchantments().isEmpty() && Bukkit.getServer() != null) {
            Registry<Enchantment> reg = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT);
            Map<Enchantment, Integer> resolved = new LinkedHashMap<>(mechanics.enchantments().size());
            for (var entry : mechanics.enchantments().entrySet()) {
                Enchantment ench = reg.get(entry.getKey());
                if (ench != null) resolved.put(ench, entry.getValue());
            }
            if (!resolved.isEmpty()) factory.enchantments(resolved);
        }
        if (mechanics.cooldownSeconds() > 0.0F) {
            factory.useCooldown(mechanics.cooldownSeconds(), mechanics.cooldownGroup());
        }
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
}
