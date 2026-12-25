package com.aether.engine.item;

import com.aether.core.config.YamlLoader;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.Holder;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.bukkit.Material;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ItemRegistry} {@link Holder.Reference} pre-binding, in-place rebinding,
 * and decoupled {@link ItemRegistry#providerEpoch()} tracking without legacy item migration hooks.
 */
final class ItemSpecHolderReloadTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void preBoundHolderRebindsInPlaceAndUnrelatedSpecReloadKeepsProviderEpochStable() {
        try (ItemRegistry items = new ItemRegistry();
             ResourceScope scope = new ResourceScope(err -> { throw new AssertionError(err); })) {
            Holder.Reference<ItemSpec> bladeRef = items.specHolder("blade");
            assertFalse(bladeRef.isBound());
            assertNull(items.buildSpec(bladeRef, null));
            assertNull(ItemSpec.build(bladeRef, items, null, null, null));

            long provEpochBefore = items.providerEpoch();
            ItemSpec ironBlade = new ItemSpec(Material.IRON_SWORD, null, 1, ItemSpec.TextPart.EMPTY, Map.of(), List.of());
            var reg1 = items.registerSpec("blade", ironBlade, "TestPack");
            assertTrue(bladeRef.isBound());
            assertSame(ironBlade, bladeRef.value());
            assertSame(bladeRef, items.findSpecHolder("blade"));
            assertEquals(provEpochBefore, items.providerEpoch());

            ItemSpec diamondBlade = new ItemSpec(Material.DIAMOND_SWORD, null, 1, ItemSpec.TextPart.EMPTY, Map.of(), List.of());
            scope.own(items.registerSpec("blade", diamondBlade, "TestPack"));
            assertSame(diamondBlade, bladeRef.value());
            assertNotSame(ironBlade, bladeRef.value());

            // Unrelated spec registration does not advance providerEpoch
            scope.own(items.registerSpec("other", YamlItemParser.parse(YamlLoader.parseString("material: STICK\n")), "TestPack"));
            assertEquals(provEpochBefore, items.providerEpoch());

            // Closing higher-priority override falls back cleanly to initial ironBlade via Holder rebind
            reg1.close();
            assertSame(diamondBlade, bladeRef.value());

            // Clearing invalidation hook executes cleanly
            diamondBlade.invalidatePrototypeCache();
        }
    }

    @Test
    void nestedSpecWrapperResolvesReboundTarget() {
        try (ItemRegistry items = new ItemRegistry()) {
            ItemSpec v1 = new ItemSpec(Material.IRON_INGOT, null, 1, ItemSpec.TextPart.EMPTY, Map.of(), List.of());
            var reg1 = items.registerSpec("core_mat", v1, "PackA");
            ItemSpec wrapper = YamlItemParser.parse(YamlLoader.parseString("item: \"spec:core_mat\"\n"));
            items.registerSpec("wrapped_mat", wrapper, "PackA");

            Holder.Reference<ItemSpec> coreHolder = items.specHolder("core_mat");
            assertSame(v1, coreHolder.value());
            assertTrue(items.isViewerIndependent("spec:wrapped_mat"));

            ItemSpec v2 = new ItemSpec(Material.GOLD_INGOT, null, 2, ItemSpec.TextPart.EMPTY, Map.of(), List.of());
            items.registerSpec("core_mat", v2, "PackB");
            assertSame(v2, coreHolder.value());

            reg1.close();
            assertSame(v2, coreHolder.value());
        }
    }
}
