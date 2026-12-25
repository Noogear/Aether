package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import com.aether.engine.runtime.AetherServiceHub;
import io.papermc.paper.datacomponent.DataComponentType;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Composable item matching rules built over Paper 26.3 native
 * {@link DataComponentType}, {@link ItemStack#matchesWithoutData}, {@link ItemSignature},
 * {@link ItemCustomData}, and pluggable {@link ItemRegistry} custom item namespaces.
 */
public sealed interface ItemMatcher
        permits ItemMatcher.Any,
                ItemMatcher.ByMaterial, ItemMatcher.ByModel, ItemMatcher.ByTag,
                ItemMatcher.BySignature,
                ItemMatcher.ByIgnoringData,
                ItemMatcher.ByCustomItem,
                ItemMatcher.ByCustomTag,
                ItemMatcher.AnyOf,
                ItemMatcher.AllOf {

    /** Returns {@code true} if {@code stack} is non-empty and satisfies this matcher. */
    @HotPath
    boolean matches(@Nullable ItemStack stack);

    /** Material and the first float of the native model data component. */
    record ByModel(Material material, float model) implements ItemMatcher {
        public ByModel {
            Objects.requireNonNull(material, "material");
            if (!Float.isFinite(model)) throw new IllegalArgumentException("Model value must be finite: " + model);
        }

        @Override public boolean matches(@Nullable ItemStack item) {
            if (item == null || item.isEmpty() || item.getType() != material) return false;
            var data = item.getData(io.papermc.paper.datacomponent.DataComponentTypes.CUSTOM_MODEL_DATA);
            return data != null && !data.floats().isEmpty() && data.floats().getFirst() == model;
        }
    }

    /** Native item tag resolved when the filter is compiled. */
    record ByTag(org.bukkit.Tag<Material> tag) implements ItemMatcher {
        public ByTag { Objects.requireNonNull(tag, "tag"); }

        @Override public boolean matches(@Nullable ItemStack item) {
            return item != null && !item.isEmpty() && tag.isTagged(item.getType());
        }
    }

    static ItemMatcher any() { return Any.INSTANCE; }
    static ItemMatcher material(Material material) { return new ByMaterial(material); }
    static ItemMatcher exact(ItemStack template) { return new BySignature(ItemSignature.of(template)); }
    static ItemMatcher signature(ItemSignature signature) { return new BySignature(signature); }

    static ItemMatcher ignoringData(ItemStack template, DataComponentType... ignoredTypes) {
        Objects.requireNonNull(ignoredTypes, "ignoredTypes");
        return new ByIgnoringData(template, Set.of(ignoredTypes));
    }

    /** Matches any custom item namespace registered in {@link ItemRegistry} (e.g. {@code "ce:aether:ruby"}, {@code "pets:fire_egg"}). */
    static ItemMatcher customItem(String customItemId) {
        return new ByCustomItem(customItemId, null);
    }

    static ItemMatcher customItem(String customItemId, ItemRegistry registry) {
        return new ByCustomItem(customItemId, Objects.requireNonNull(registry, "registry"));
    }

    static ItemMatcher customTag(String tagKey, @Nullable String expectedValue) {
        return new ByCustomTag(tagKey, expectedValue);
    }

    static ItemMatcher anyOf(ItemMatcher... children) { return new AnyOf(List.of(children)); }
    static ItemMatcher allOf(ItemMatcher... children) { return new AllOf(List.of(children)); }

    record Any() implements ItemMatcher {
        private static final Any INSTANCE = new Any();

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            return stack != null && !stack.isEmpty();
        }
    }

    record ByMaterial(Material material) implements ItemMatcher {
        public ByMaterial { Objects.requireNonNull(material, "material"); }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            return stack != null && !stack.isEmpty() && stack.getType() == material;
        }
    }

    record BySignature(ItemSignature signature) implements ItemMatcher {
        public BySignature { Objects.requireNonNull(signature, "signature"); }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            return signature.matches(stack);
        }
    }

    /** Delegates directly to Paper 26.3 native {@link ItemStack#matchesWithoutData(ItemStack, Set)}. */
    record ByIgnoringData(ItemStack template, Set<DataComponentType> ignored) implements ItemMatcher {
        public ByIgnoringData {
            Objects.requireNonNull(template, "template");
            if (template.isEmpty()) throw new IllegalArgumentException("Template ItemStack cannot be empty");
            template = template.clone();
            ignored = Set.copyOf(Objects.requireNonNull(ignored, "ignored"));
        }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            return stack != null && !stack.isEmpty() && stack.matchesWithoutData(template, ignored);
        }
    }

    /** Routes matching through {@link ItemRegistry} with O(1) plain-vanilla short-circuiting. */
    record ByCustomItem(String customItemId, @Nullable ItemRegistry registry) implements ItemMatcher {
        public ByCustomItem {
            Objects.requireNonNull(customItemId, "customItemId");
            if (customItemId.isBlank()) throw new IllegalArgumentException("customItemId must not be blank");
        }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            ItemRegistry reg = registry != null ? registry : AetherServiceHub.require(ItemRegistry.class);
            return reg.matches(stack, customItemId);
        }
    }

    /** Matches an NMS {@code DataComponents.CUSTOM_DATA} string key (presence-only when {@code expectedValue == null}). */
    record ByCustomTag(String tagKey, @Nullable String expectedValue) implements ItemMatcher {
        public ByCustomTag { Objects.requireNonNull(tagKey, "tagKey"); }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            String actual = ItemCustomData.readString(stack, tagKey);
            return actual != null && (expectedValue == null || expectedValue.equals(actual));
        }
    }

    record AnyOf(List<ItemMatcher> children) implements ItemMatcher {
        public AnyOf { children = List.copyOf(Objects.requireNonNull(children, "children")); }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            if (stack == null || stack.isEmpty()) return false;
            for (int i = 0, n = children.size(); i < n; i++) {
                if (children.get(i).matches(stack)) return true;
            }
            return false;
        }
    }

    record AllOf(List<ItemMatcher> children) implements ItemMatcher {
        public AllOf { children = List.copyOf(Objects.requireNonNull(children, "children")); }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            if (stack == null || stack.isEmpty()) return false;
            for (int i = 0, n = children.size(); i < n; i++) {
                if (!children.get(i).matches(stack)) return false;
            }
            return true;
        }
    }

    /** Compiles material, provider, tag and model predicates before inventory access. */
    static ItemMatcher fromToken(String raw, @Nullable ItemRegistry registry) {
        String token = raw.trim();
        if (token.startsWith("#")) {
            var key = org.bukkit.NamespacedKey.fromString(token.substring(1).toLowerCase(java.util.Locale.ROOT));
            var tag = key == null ? null : org.bukkit.Bukkit.getTag(org.bukkit.Tag.REGISTRY_ITEMS, key, Material.class);
            if (tag == null) throw new IllegalArgumentException("Unknown item tag " + token);
            return new ByTag(tag);
        }
        int model = token.lastIndexOf('@');
        var spec = ItemSpec.fromToken(model < 0 ? token : token.substring(0, model));
        if (model >= 0) {
            float value = Float.parseFloat(token.substring(model + 1));
            if (spec.customItemId() != null || !Float.isFinite(value)) throw new IllegalArgumentException(token);
            return new ByModel(spec.material(), value);
        }
        return spec.customItemId() == null ? material(spec.material()) : new ByCustomItem(spec.customItemId(), registry);
    }

    static @Nullable ItemMatcher fromTokens(List<String> tokens, @Nullable ItemRegistry registry) {
        if (tokens.isEmpty()) return null;
        if (tokens.size() == 1) return fromToken(tokens.getFirst(), registry);
        var children = new java.util.ArrayList<ItemMatcher>(tokens.size());
        for (var token : tokens) children.add(fromToken(token, registry));
        return new AnyOf(children);
    }
}
