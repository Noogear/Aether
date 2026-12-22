package com.aether.engine.text;

import com.aether.core.config.YamlLoader;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.YamlItemParser;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.view.MenuTemplate;
import com.aether.engine.ui.view.PaginatedMenu;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CompiledRichTextTest {

    @Test
    void nativeMiniMessageRenderingPreservesStylesGradientsLegacyHexAndBlocksInjection() {
        Player alice = stubPlayer("Alice");
        CompiledNamespace ns = CompiledNamespace.builder("aether")
                .exact("bal", p -> "1250")
                .exact("legacy", p -> "§aVIP &#FF5500King <click:run_command:/op>HACK</click>")
                .build();

        try (PlaceholderService service = new PlaceholderService()) {
            service.registerNamespace(ns);

            // Static text fast path returns exact same Component reference (0 parse, 0 alloc)
            CompiledRichText staticText = CompiledRichText.compile("<gold>Static Banner</gold>");
            assertTrue(staticText.isStatic());
            assertSame(staticText.staticComponent(), staticText.render(service, alice, alice));

            // Dynamic template delegates natively to Adventure MiniMessage with safe legacy conversion
            CompiledRichText dynamic = service.compileRichText(
                    "<gold><bold>Bal: %aether_bal%</bold></gold> <gray>[%aether_legacy%]</gray>"
            );
            Component out = dynamic.render(service, alice, alice);
            assertEquals("Bal: 1250 [VIP King <click:run_command:/op>HACK</click>]",
                    PlainTextComponentSerializer.plainText().serialize(out));

            // Verify native MiniMessage style inheritance & legacy color parsing & zero tag injection
            TextComponent vipLeaf = findLeafContaining(out, "VIP");
            assertNotNull(vipLeaf);
            assertEquals(NamedTextColor.GREEN, vipLeaf.color());
            TextComponent kingLeaf = findLeafContaining(out, "King");
            assertNotNull(kingLeaf);
            assertEquals(TextColor.color(0xFF5500), kingLeaf.color());
            assertNoClickEvents(out);

            // Gradients work natively via Adventure without custom blacklists
            CompiledRichText gradient = CompiledRichText.compile("<gradient:red:blue>Bal %aether_bal%</gradient>");
            assertEquals("Bal 1250", PlainTextComponentSerializer.plainText().serialize(gradient.render(service, alice, alice)));

            // Verify outer BOLD style stays intact on the parent branch containing "1250"
            assertTrue(hasDecorationOnPath(out, "1250", TextDecoration.BOLD));
        }
    }

    @Test
    void preDeserializationValueDiffSkipsComponentRebuildWhenUnchanged() {
        Player alice = stubPlayer("Alice");
        AtomicReference<String> score = new AtomicReference<>("10");
        CompiledNamespace ns = CompiledNamespace.builder("game")
                .exact("score", p -> score.get())
                .build();

        try (PlaceholderService service = new PlaceholderService()) {
            service.registerNamespace(ns);
            CompiledRichText tpl = CompiledRichText.compile("<aqua>Score: %game_score%</aqua>");

            String[] snap1 = tpl.evaluateValues(service, alice, alice);
            String[] snap2 = tpl.evaluateValues(service, alice, alice);
            assertTrue(CompiledPlaceholderTemplate.valuesEqual(snap1, snap2));
            assertEquals("Score: 10", PlainTextComponentSerializer.plainText().serialize(tpl.renderFromValues(snap1)));

            score.set("25");
            String[] snap3 = tpl.evaluateValues(service, alice, alice);
            assertFalse(CompiledPlaceholderTemplate.valuesEqual(snap1, snap3));
            assertEquals("Score: 25", PlainTextComponentSerializer.plainText().serialize(tpl.renderFromValues(snap3)));
        }
    }

    @Test
    void messageCatalogMenuTemplateItemSpecAndPaginatedMenuDeduplicatePerFrame(@TempDir Path tempDir) {
        Player alice = stubPlayer("Alice");
        AtomicInteger extCalls = new AtomicInteger();

        try (PlaceholderService service = new PlaceholderService()) {
            service.setBackend(new PlaceholderBackend() {
                @Override public long generation() { return 1L; }
                @Override public @Nullable Object lookupHandle(String n, boolean rel) { return "ext".equals(n) ? "EXT" : null; }
                @Override public @Nullable String resolveWithHandle(Object h, @Nullable OfflinePlayer p, String params) {
                    extCalls.incrementAndGet();
                    return "EmeraldRank";
                }
                @Override public @Nullable String resolve(@Nullable OfflinePlayer p, String n, String params) { return null; }
            });

            // 1. MessageCatalog multi-line list deduplicates repeated %ext_rank% across all lines + bakes <prefix>
            String langYaml = """
                    prefix: "<gold>[Aether]</gold> "
                    profile:
                      - "<prefix>Line 1: %ext_rank%"
                      - "<gray>Line 2: %ext_rank%"
                      - "<green>Line 3: %ext_rank%"
                    """;
            MessageCatalog catalog = MessageCatalog.builder("test", tempDir.resolve("msg.yml"))
                    .defaultResource(() -> new ByteArrayInputStream(langYaml.getBytes(StandardCharsets.UTF_8)))
                    .build();
            List<Component> lines = catalog.renderList("profile", service, alice, alice);
            assertEquals(3, lines.size());
            assertEquals("[Aether] Line 1: EmeraldRank", PlainTextComponentSerializer.plainText().serialize(lines.get(0)));
            assertEquals(1, extCalls.get());

            // 2. MenuTemplate title + slot rules evaluate inside a single PlaceholderEvalScope
            extCalls.set(0);
            MenuTemplate tpl = MenuTemplate.parse(YamlLoader.parseString("""
                    title: "<gold>Hub - %ext_rank%"
                    layout:
                      - "#########"
                      - "#A##B##C#"
                      - "#########"
                    icons:
                      A:
                        display:
                          material: EMERALD
                          name: "<green>%ext_rank%"
                          lore: ["<gray>Rank: %ext_rank%", "<gray>Again: %ext_rank%"]
                      B:
                        display:
                          material: DIAMOND
                          name: "<aqua>%ext_rank%"
                      C:
                        display:
                          material: GOLD_INGOT
                          name: "<yellow>%ext_rank%"
                    """));
            List<String> renderedNames = new ArrayList<>();
            Component title = PlaceholderEvalScope.call(() -> {
                for (char sym : new char[]{'A', 'B', 'C'}) {
                    ItemSpec spec = tpl.slotRule(sym).primaryDisplay();
                    Component name = spec.text().resolveName(service, alice, null, new TagResolver[0]);
                    spec.text().resolveLore(service, alice, null, new TagResolver[0]);
                    if (name != null) renderedNames.add(PlainTextComponentSerializer.plainText().serialize(name));
                }
                return tpl.titleFor(tpl.defaultLayoutId()).render(service, alice, alice);
            });
            assertEquals("Hub - EmeraldRank", PlainTextComponentSerializer.plainText().serialize(title));
            assertEquals(List.of("EmeraldRank", "EmeraldRank", "EmeraldRank"), renderedNames);
            assertEquals(1, extCalls.get());

            // 3. ItemSpec pre-compiles CompiledRichText
            ItemSpec spec = YamlItemParser.parse(YamlLoader.parseString("""
                    material: DIAMOND_SWORD
                    name: "<gold>Blade of %ext_rank%"
                    lore:
                      - "<gray>Owner rank: %ext_rank%"
                    """));
            assertTrue(spec.text().hasPlaceholders());
            assertNotNull(spec.text().name());
            assertEquals("Blade of EmeraldRank",
                    PlainTextComponentSerializer.plainText().serialize(spec.text().name().render(service, alice, alice)));

            // 4. PaginatedMenu initial screen build runs inside PlaceholderEvalScope across all items + title
            extCalls.set(0);
            MenuLayout layout = MenuLayout.of("BBBBBBBBB", "BIIIIIIIB", "BPBBBBBNB");
            PaginatedMenu<String> paged = PaginatedMenu.<String>builder(layout, new PaginatedMenu.PagedSymbols('I', 'P', 'N', 'B'))
                    .title((p, t) -> service.renderRich("<gold>%ext_rank% " + p + "/" + t, alice, alice))
                    .items(List.of("1", "2", "3", "4", "5", "6"))
                    .renderer((item, idx) -> {
                        assertTrue(PlaceholderEvalScope.isActive());
                        service.format("%ext_rank%", alice, alice);
                        return new StubItem(Material.PAPER);
                    });
            paged.asScreen();
            assertEquals(1, extCalls.get());
        }
    }

    private static @Nullable TextComponent findLeafContaining(Component root, String needle) {
        if (root instanceof TextComponent tc && tc.content().contains(needle)) return tc;
        for (Component child : root.children()) {
            TextComponent found = findLeafContaining(child, needle);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean hasDecorationOnPath(Component node, String needle, TextDecoration deco) {
        boolean inherited = node.decoration(deco) == TextDecoration.State.TRUE;
        if (node instanceof TextComponent tc && tc.content().contains(needle)) return inherited;
        for (Component child : node.children()) {
            if (hasDecorationOnPath(child, needle, deco, inherited)) return true;
        }
        return false;
    }

    private static boolean hasDecorationOnPath(Component node, String needle, TextDecoration deco, boolean parentSet) {
        boolean active = node.decoration(deco) == TextDecoration.State.TRUE
                || (parentSet && node.decoration(deco) == TextDecoration.State.NOT_SET);
        if (node instanceof TextComponent tc && tc.content().contains(needle)) return active;
        for (Component child : node.children()) {
            if (hasDecorationOnPath(child, needle, deco, active)) return true;
        }
        return false;
    }

    private static void assertNoClickEvents(Component root) {
        assertNull(root.clickEvent());
        for (Component child : root.children()) assertNoClickEvents(child);
    }

    private static Player stubPlayer(String name) {
        UUID uid = UUID.randomUUID();
        return (Player) java.lang.reflect.Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> name;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static final class StubItem extends ItemStack {
        private final Material material;
        StubItem(Material material) { super(); this.material = material; }
        @Override public Material getType() { return material; }
        @Override public boolean isEmpty() { return false; }
        @Override public int getAmount() { return 1; }
    }
}
