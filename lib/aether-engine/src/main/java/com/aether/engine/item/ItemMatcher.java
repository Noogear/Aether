package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import io.papermc.paper.datacomponent.DataComponentType;
import net.kyori.adventure.key.Key;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Composable, zero-{@code ItemMeta} item matching rules built over Paper 26.3 native
 * {@link DataComponentType}, {@link ItemStack#matchesWithoutData}, {@link ItemSignature},
 * {@link ItemFastOps}, and CraftEngine custom item keys.
 */
public sealed interface ItemMatcher
        permits ItemMatcher.Any,
                ItemMatcher.ByMaterial,
                ItemMatcher.BySignature,
                ItemMatcher.ByIgnoringData,
                ItemMatcher.ByCraftEngine,
                ItemMatcher.ByCustomTag,
                ItemMatcher.AnyOf,
                ItemMatcher.AllOf {

    /** Returns {@code true} if {@code stack} is non-empty and satisfies this matcher. */
    @HotPath
    boolean matches(@Nullable ItemStack stack);

    static ItemMatcher any() {
        return Any.INSTANCE;
    }

    static ItemMatcher material(Material material) {
        return new ByMaterial(material);
    }

    static ItemMatcher exact(ItemStack template) {
        return new BySignature(ItemSignature.of(template));
    }

    static ItemMatcher signature(ItemSignature signature) {
        return new BySignature(signature);
    }

    static ItemMatcher ignoringData(ItemStack template, DataComponentType... ignoredTypes) {
        Objects.requireNonNull(ignoredTypes, "ignoredTypes");
        return new ByIgnoringData(template, Set.of(ignoredTypes));
    }

    static ItemMatcher craftEngine(Key customItemId) {
        return new ByCraftEngine(customItemId);
    }

    static ItemMatcher customTag(String tagKey, @Nullable String expectedValue) {
        return new ByCustomTag(tagKey, expectedValue);
    }

    static ItemMatcher anyOf(ItemMatcher... children) {
        return new AnyOf(List.of(children));
    }

    static ItemMatcher allOf(ItemMatcher... children) {
        return new AllOf(List.of(children));
    }

    record Any() implements ItemMatcher {
        private static final Any INSTANCE = new Any();

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            return stack != null && !stack.isEmpty();
        }
    }

    record ByMaterial(Material material) implements ItemMatcher {
        public ByMaterial {
            Objects.requireNonNull(material, "material");
        }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            return stack != null && !stack.isEmpty() && stack.getType() == material;
        }
    }

    record BySignature(ItemSignature signature) implements ItemMatcher {
        public BySignature {
            Objects.requireNonNull(signature, "signature");
        }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            return signature.matches(stack);
        }
    }

    /** Delegates directly to Paper 26.3 native {@link ItemStack#matchesWithoutData(ItemStack, Set)}. */
    record ByIgnoringData(ItemStack template, Set<DataComponentType> ignored) implements ItemMatcher {
        public ByIgnoringData {
            Objects.requireNonNull(template, "template");
            if (template.isEmpty()) {
                throw new IllegalArgumentException("Template ItemStack cannot be empty");
            }
            template = template.clone();
            ignored = Set.copyOf(Objects.requireNonNull(ignored, "ignored"));
        }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            return stack != null && !stack.isEmpty() && stack.matchesWithoutData(template, ignored);
        }
    }

    record ByCraftEngine(Key customItemId) implements ItemMatcher {
        public ByCraftEngine {
            Objects.requireNonNull(customItemId, "customItemId");
        }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            return customItemId.equals(ItemFastOps.craftEngineKey(stack));
        }
    }

    /** Matches an NMS {@code DataComponents.CUSTOM_DATA} string key (presence-only when {@code expectedValue == null}). */
    record ByCustomTag(String tagKey, @Nullable String expectedValue) implements ItemMatcher {
        public ByCustomTag {
            Objects.requireNonNull(tagKey, "tagKey");
        }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            String actual = ItemFastOps.readCustomString(stack, tagKey);
            if (actual == null) {
                return false;
            }
            return expectedValue == null || expectedValue.equals(actual);
        }
    }

    record AnyOf(List<ItemMatcher> children) implements ItemMatcher {
        public AnyOf {
            children = List.copyOf(Objects.requireNonNull(children, "children"));
        }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            if (stack == null || stack.isEmpty()) {
                return false;
            }
            for (int i = 0, n = children.size(); i < n; i++) {
                if (children.get(i).matches(stack)) {
                    return true;
                }
            }
            return false;
        }
    }

    record AllOf(List<ItemMatcher> children) implements ItemMatcher {
        public AllOf {
            children = List.copyOf(Objects.requireNonNull(children, "children"));
        }

        @Override
        public boolean matches(@Nullable ItemStack stack) {
            if (stack == null || stack.isEmpty()) {
                return false;
            }
            for (int i = 0, n = children.size(); i < n; i++) {
                if (!children.get(i).matches(stack)) {
                    return false;
                }
            }
            return true;
        }
    }
}
