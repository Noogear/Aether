package com.aether.engine.item;

import com.aether.core.kernel.ComponentContainer;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.ItemSpriteLookup;
import com.aether.engine.text.SpriteRef;
import com.aether.engine.text.TextParams;
import com.aether.engine.text.VanillaSpriteTable;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewServices;
import com.aether.engine.ui.view.internal.ViewExecutionContext;
import io.papermc.paper.datacomponent.DataComponentType;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ObjectComponent;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;
import net.kyori.adventure.text.object.SpriteObjectContents;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ItemSpriteResolverTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void bundledOfflineTableCoversVanillaItemsBlocksIrregularMappingsAndOverrides(@TempDir Path tempDir) throws Exception {
        assertTrue(VanillaSpriteTable.bundledEntryCount() >= 1200,
                "Expected >= 1200 MC 26.3 sprite entries, got " + VanillaSpriteTable.bundledEntryCount());

        assertSprite(VanillaSpriteTable.resolve(Material.DIAMOND), "minecraft:items", "minecraft:item/diamond");
        assertSprite(VanillaSpriteTable.resolve(Material.STONE), "minecraft:blocks", "minecraft:block/stone");
        assertSprite(VanillaSpriteTable.resolve(Material.GRASS_BLOCK), "minecraft:blocks", "minecraft:block/grass_block_side");
        assertSprite(VanillaSpriteTable.resolve(Material.COMPASS), "minecraft:items", "minecraft:item/compass_16");
        assertSprite(VanillaSpriteTable.resolve(Material.CLOCK), "minecraft:items", "minecraft:item/clock_00");
        assertSprite(VanillaSpriteTable.resolve(Material.OAK_DOOR), "minecraft:items", "minecraft:item/oak_door");
        assertSprite(VanillaSpriteTable.resolve(Material.OAK_SLAB), "minecraft:blocks", "minecraft:block/oak_planks");
        assertSprite(VanillaSpriteTable.resolve(Material.RED_CARPET), "minecraft:blocks", "minecraft:block/red_wool");
        assertNull(VanillaSpriteTable.resolve(Material.AIR));

        Path overrideFile = tempDir.resolve("override.tsv");
        Files.writeString(overrideFile, "DIAMOND\tblocks\tblock/diamond_block\n");
        ItemSpriteResolver resolver = new ItemSpriteResolver(null);
        resolver.reloadOverrides(overrideFile);
        Component overridden = resolver.resolveItemSprite("diamond");
        SpriteObjectContents sprite = extractSprite(overridden);
        assertEquals(Key.key("minecraft:blocks"), sprite.atlas());
        assertEquals(Key.key("minecraft:block/diamond_block"), sprite.sprite());
    }

    @Test
    void resolvesDataComponentsCustomProviderSpiAndSpecChaining() {
        // Tier 2: DataComponentTypes.PROFILE on PLAYER_HEAD & custom ITEM_MODEL
        StubItem headItem = new StubItem(Material.PLAYER_HEAD);
        UUID skinId = UUID.randomUUID();
        headItem.setStubData(DataComponentTypes.PROFILE, ResolvableProfile.resolvableProfile().uuid(skinId).build());
        Component headComp = ItemSpriteResolver.resolve(headItem, null, null);
        PlayerHeadObjectContents headObj = assertInstanceOf(
                PlayerHeadObjectContents.class,
                assertInstanceOf(ObjectComponent.class, headComp).contents()
        );
        assertEquals(skinId, headObj.id());
        assertTrue(headObj.hat());

        StubItem modeled = new StubItem(Material.PAPER);
        modeled.setStubData(DataComponentTypes.ITEM_MODEL, Key.key("myserver:ruby_blade"));
        SpriteObjectContents customModelSprite = extractSprite(ItemSpriteResolver.resolve(modeled, null, null));
        assertEquals(SpriteRef.ATLAS_ITEMS, customModelSprite.atlas());
        assertEquals(Key.key("myserver:item/ruby_blade"), customModelSprite.sprite());

        // Tier 1: CustomItemProvider#resolveSprite SPI + spec: chain
        try (ItemRegistry items = new ItemRegistry()) {
            Component ceGlyph = Component.text("\uE101").font(Key.key("ce:icons"));
            items.registerProvider(new CustomItemProvider() {
                @Override public String namespace() { return "craftengine"; }
                @Override public List<String> aliases() { return List.of("ce"); }
                @Override public @Nullable ItemStack buildItem(String localId, @Nullable Player viewer) { return null; }
                @Override public @Nullable String identifyItem(ItemStack stack) { return null; }
                @Override public @Nullable Component resolveSprite(String localId, @Nullable ItemStack stack) {
                    return "mythic_core".equals(localId) ? ceGlyph : null;
                }
            }, "test");
            ItemSpec spec = ItemSpec.fromToken("ce:mythic_core");
            items.registerSpec("boss_drop", spec, "test");

            ItemSpriteResolver resolver = new ItemSpriteResolver(items);
            assertEquals(ceGlyph, resolver.resolveItemSprite("ce:mythic_core"));
            assertEquals(ceGlyph, resolver.resolveItemSprite("spec:boss_drop"));
            assertEquals(ceGlyph, resolver.resolve(new StubItem(Material.PAPER), "ce:mythic_core"));
        }
    }

    @Test
    void compiledRichTextItemSpriteTagAndViewParamsExposeItemSpriteAndPlayerHead() {
        // Static vanilla <item_sprite:diamond> compiles directly into staticComponent
        CompiledRichText vanillaTag = CompiledRichText.compile("<item_sprite:diamond> <gold>Gem");
        assertTrue(vanillaTag.isStatic());
        List<ObjectComponent> vanillaObjs = collectObjects(vanillaTag.render());
        assertEquals(1, vanillaObjs.size());
        SpriteObjectContents gemSprite = assertInstanceOf(SpriteObjectContents.class, vanillaObjs.get(0).contents());
        assertEquals(Key.key("minecraft:item/diamond"), gemSprite.sprite());

        // Dynamic custom <item_sprite:ce:mythic_core> stays dynamic and queries hub ItemSpriteLookup live
        CompiledRichText customTag = CompiledRichText.compile("<item_sprite:ce:mythic_core> Core");
        assertFalse(customTag.isStatic());

        Plugin stubPlugin = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getName" -> "TestHost";
                    case "equals" -> p == a[0];
                    case "hashCode" -> 42;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        try (ItemRegistry items = new ItemRegistry();
             ComponentContainer container = ComponentContainer.root("test", err -> { throw new AssertionError(err); })) {
            Component mythicIcon = SpriteRef.of("items", "item/nether_star").toComponent();
            items.registerProvider(new CustomItemProvider() {
                @Override public String namespace() { return "craftengine"; }
                @Override public List<String> aliases() { return List.of("ce"); }
                @Override public @Nullable ItemStack buildItem(String localId, @Nullable Player viewer) { return null; }
                @Override public @Nullable String identifyItem(ItemStack stack) { return null; }
                @Override public @Nullable Component resolveSprite(String localId, @Nullable ItemStack stack) {
                    return "mythic_core".equals(localId) ? mythicIcon : null;
                }
            }, "test");
            ItemSpriteResolver resolver = new ItemSpriteResolver(items);
            container.register(ItemSpriteResolver.class, resolver);
            container.register(ItemSpriteLookup.class, resolver);
            AetherServiceHub.install(stubPlugin, container);
            try {
                List<ObjectComponent> liveObjs = collectObjects(customTag.render());
                assertEquals(1, liveObjs.size());
                SpriteObjectContents star = assertInstanceOf(SpriteObjectContents.class, liveObjs.get(0).contents());
                assertEquals(Key.key("minecraft:item/nether_star"), star.sprite());

                // ViewExecutionContext exposes both {item.sprite} and {player.head}
                UUID viewerId = UUID.randomUUID();
                Player viewer = stubPlayer(viewerId, "Alice");
                var meta = new ViewExecutionContext.ViewMeta("shop", null, "dialog", "default", 1, 0, false, 0);
                var snap = new ViewExecutionContext.Snapshot(
                        meta, viewer, Map.of(), Map.of(), Set.of(), Map.of(),
                        com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot.EMPTY, id -> null
                );
                Entry entry = Entry.of(new StubItem(Material.EMERALD), TextParams.EMPTY);
                var services = new ViewServices(null, null, items, null, null, null, null, null, TextParams.EMPTY);
                var ctx = ViewExecutionContext.create(snap, null, null, entry, null, services);
                TextParams params = ViewExecutionContext.asTextParams(ctx);

                CompiledRichText rowTpl = CompiledRichText.compile("{item.sprite} {player.head}");
                List<ObjectComponent> rowObjs = collectObjects(rowTpl.render(null, viewer, viewer, params));
                assertEquals(2, rowObjs.size());
                SpriteObjectContents em = assertInstanceOf(SpriteObjectContents.class, rowObjs.get(0).contents());
                assertEquals(Key.key("minecraft:item/emerald"), em.sprite());
                PlayerHeadObjectContents ph = assertInstanceOf(PlayerHeadObjectContents.class, rowObjs.get(1).contents());
                assertEquals(viewerId, ph.id());
            } finally {
                AetherServiceHub.uninstall(stubPlugin);
            }
        }
    }

    private static void assertSprite(@Nullable SpriteRef ref, String expectedAtlas, String expectedSprite) {
        assertNotNull(ref);
        assertEquals(Key.key(expectedAtlas), ref.atlas());
        assertEquals(Key.key(expectedSprite), ref.sprite());
    }

    private static SpriteObjectContents extractSprite(@Nullable Component comp) {
        ObjectComponent obj = assertInstanceOf(ObjectComponent.class, comp);
        return assertInstanceOf(SpriteObjectContents.class, obj.contents());
    }

    private static List<ObjectComponent> collectObjects(Component root) {
        List<ObjectComponent> out = new ArrayList<>();
        collectInto(root, out);
        return out;
    }

    private static void collectInto(Component node, List<ObjectComponent> out) {
        if (node instanceof ObjectComponent obj) out.add(obj);
        for (Component child : node.children()) collectInto(child, out);
    }

    private static Player stubPlayer(UUID uid, String name) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> name;
                    case "locale" -> Locale.UK;
                    case "hasPermission" -> true;
                    case "isOnline" -> true;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static final class StubItem extends ItemStack {
        private final Material material;
        private final Map<DataComponentType.Valued<?>, Object> data = new HashMap<>();

        StubItem(Material material) {
            super();
            this.material = material;
        }

        <T> void setStubData(DataComponentType.Valued<T> type, T value) {
            data.put(type, value);
        }

        @Override public Material getType() { return material; }
        @Override public boolean isEmpty() { return false; }
        @Override public int getAmount() { return 1; }

        @SuppressWarnings("unchecked")
        @Override
        public <T> @Nullable T getData(DataComponentType.Valued<T> type) {
            return (T) data.get(type);
        }
    }
}
