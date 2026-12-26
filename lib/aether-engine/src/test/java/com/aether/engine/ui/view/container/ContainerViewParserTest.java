package com.aether.engine.ui.view.container;

import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ExecutionContext;
import com.aether.engine.ui.view.core.UiAction;
import com.aether.engine.ui.view.core.ViewCatalog;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuKind;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import com.aether.engine.ui.view.core.ViewDataSource;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ContainerViewParserTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final String BAG_YAML = """
            id: "bag"
            title:
              owned: "<gold>我的宠物 <dark_gray>({source.count}/{source.total} · {page.current}/{page.total})"
              shop: "<aqua>宠物商店 <dark_gray>(购买 x{var.buy_amount} · {page.current}/{page.total})"
            options:
              permission: "aetherpets.menu.bag"
              min-click-delay: 75
              default-layout: owned
              back-on-esc: true
            vars:
              click_sound: "minecraft:ui.button.click"
              show_locked: "{arg.show_locked:-false}"
              buy_amount: "{arg.amount:-1}"
            events:
              open:
                - "sound: minecraft:block.chest.open 0.6 1.2"
              close:
                - "sound: minecraft:block.chest.close 0.5 1.0"
            layout:
              owned:
                - "T#S#V####"
                - "#PPPPPPP#"
                - "#PPPPPPP#"
                - "#PPPPPPP#"
                - "K<#R#D#>X"
              shop:
                - "T#S#A####"
                - "#BBBBBBB#"
                - "#BBBBBBB#"
                - "#BBBBBBB#"
                - "K<#R###>X"
            icons:
              "#":
                display:
                  material: GRAY_STAINED_GLASS_PANE
                  hide-tooltip: true
              T:
                display:
                  material: LIGHT_BLUE_DYE
                  name: "<aqua><bold>当前：宠物商店"
                  lore: ["<gray>点击切回我的宠物"]
                actions: ["layout: owned", "sound: {var.click_sound} 0.8 1.2"]
                icons:
                  - condition: "{menu.layout} == owned"
                    display:
                      material: LIME_DYE
                      name: "<green><bold>当前：我的宠物"
                      lore: ["<gray>点击切换到宠物商店"]
                      glint: true
                    actions: ["layout: shop", "sound: {var.click_sound} 0.8 1.2"]
              S:
                display:
                  material: COMPASS
                  name: "<aqua>搜索"
                  lore: ["<gray>点击打开输入框筛选当前列表"]
                actions:
                  - "prompt: _q;<gold>搜索宠物;<gray>输入宠物名称或 ID;;48"
                  - "filter: query {var._q}"
                icons:
                  - condition: "{filter.has_query}"
                    display:
                      material: SPYGLASS
                      name: "<yellow>搜索中：<white>{filter.query}"
                      lore:
                        - "<gray>左键修改搜索词"
                        - "<red>右键清除全部筛选"
                      glint: true
                    actions:
                      left:
                        - "prompt: _q;<gold>搜索宠物;<gray>输入宠物名称或 ID;{filter.query};48"
                        - "filter: query {var._q}"
                      right:
                        - "filter: clear"
                        - "sound: {var.click_sound} 0.8 1.2"
              V:
                display:
                  material: ENDER_PEARL
                  name: "<gray>显示未解锁：关闭"
                actions: ["toggle: show_locked", "sound: {var.click_sound} 0.8 1.2"]
                icons:
                  - condition: "{var.show_locked} == true"
                    display:
                      material: ENDER_EYE
                      name: "<green>显示未解锁：开启"
              A:
                display:
                  material: GOLD_NUGGET
                  name: "<gold>购买数量：<white>x{var.buy_amount}"
                actions:
                  left: ["inc: buy_amount 1;1;64", "sound: {var.click_sound} 0.8 1.2"]
                  right: ["inc: buy_amount -1;1;64", "sound: {var.click_sound} 0.8 1.2"]
                  middle: ["set: buy_amount 1", "sound: {var.click_sound} 0.8 1.2"]
                  shift_left:
                    - "prompt: _qty;<gold>自定义购买数量;<gray>请输入 1~64 之间的整数;{var.buy_amount};3"
                    - condition: "is_int({var._qty}) && {var._qty} >= 1 && {var._qty} <= 64"
                      deny:
                        - "actionbar: <red>请输入 1~64 之间的有效整数！"
                        - "sound: minecraft:entity.villager.no 0.8 1.0"
                        - "return"
                    - "set: buy_amount {var._qty}"
                    - "actionbar: <green>已设置购买数量为 x{var.buy_amount}"
                    - "sound: {var.click_sound} 0.8 1.2"
              P:
                source: pets
                display:
                  name: "<gold>{item.name} <dark_gray>#{slot.global_number}"
                  lore: ["{item.lore}", "", "<yellow>左键召唤 · Shift+右键进入详情"]
                icons:
                  - condition: "{source.loading} && {slot.is_center}"
                    display: { material: CLOCK, name: "<yellow>正在加载宠物..." }
                  - condition: "{source.empty} && {filter.active} && {slot.is_center}"
                    display: { material: COMPASS, name: "<yellow>未找到符合条件的宠物" }
                    actions: ["filter: clear", "sound: {var.click_sound} 0.8 1.2"]
                  - condition: "{source.empty} && {slot.is_center}"
                    display: { material: BARRIER, name: "<gray>你还没有任何宠物" }
                    actions: ["layout: shop", "sound: {var.click_sound} 0.8 1.2"]
                  - condition: "!{slot.has_item}"
                    display: { material: AIR }
                  - condition: "{pet.unlocked} == false"
                    display:
                      material: GRAY_DYE
                      name: "<red>未解锁 · {item.name}"
                      lore: ["{item.lore}", "", "<gray>前往宠物商店获取"]
                    actions:
                      all:
                        - "actionbar: <red>你尚未解锁该宠物"
                        - "sound: minecraft:entity.villager.no 0.8 1.0"
                  - condition: "{pet.selected} == true"
                    display:
                      name: "<green>✓ {item.name} <dark_gray>#{slot.global_number}"
                      glint: true
                      lore: ["{item.lore}", "", "<green>● 当前已召唤"]
                    actions:
                      right:
                        - "player: pet dismiss"
                        - "refresh: D"
                        - "sound: minecraft:entity.enderman.teleport 0.7 1.2"
                      shift_right:
                        - "open: silent detail pet_id={pet.id} tier={pet.tier}"
                actions:
                  left:
                    - "player: pet spawn {pet.id}"
                    - "sound: minecraft:entity.experience_orb.pickup 0.8 1.2"
                  shift_right:
                    - "open: silent detail pet_id={pet.id} tier={pet.tier}"
              B:
                source: shop_pets
                display:
                  name: "<aqua>{item.name}"
                  lore: ["{item.lore}", "", "<gray>单价：<gold>{shop.price}"]
                icons:
                  - condition: "{source.empty} && {slot.is_center}"
                    display: { material: BARRIER, name: "<gray>暂无在售商品" }
                  - condition: "!{slot.has_item}"
                    display: { material: AIR }
                actions:
                  left:
                    - "confirm: <gold>确认购买;<gray>确认购买 <white>x{var.buy_amount} {item.name} <gray>吗？;<green>确认购买;<gray>取消"
                    - "player: pet buy {shop.id} {var.buy_amount}"
                    - "sound: minecraft:entity.experience_orb.pickup 0.8 1.2"
              D:
                display: { material: GRAY_STAINED_GLASS_PANE, hide-tooltip: true }
                icons:
                  - condition: "{slot.armed} && %aetherpets_has_active% == true"
                    display: { material: RED_CONCRETE, name: "<red><bold>再次点击确认收回宠物", hide-tooltip: false }
                    actions: ["player: pet dismiss", "sound: minecraft:entity.enderman.teleport 0.7 1.0"]
                  - condition: "%aetherpets_has_active% == true"
                    display: { material: LEAD, name: "<red>收回当前宠物", hide-tooltip: false }
                    actions: ["arm: 4000", "sound: minecraft:block.note_block.pling 0.8 0.6"]
              "<":
                display: { material: GRAY_STAINED_GLASS_PANE, hide-tooltip: true }
                icons:
                  - condition: "{page.has_prev}"
                    display: { material: ARROW, name: "<yellow>上一页", hide-tooltip: false }
                    actions: ["page: prev", "sound: {var.click_sound} 0.8 1.2"]
              ">":
                display: { material: GRAY_STAINED_GLASS_PANE, hide-tooltip: true }
                icons:
                  - condition: "{page.has_next}"
                    display: { material: ARROW, name: "<yellow>下一页", hide-tooltip: false }
                    actions: ["page: next", "sound: {var.click_sound} 0.8 1.2"]
              K:
                display: { material: GRAY_STAINED_GLASS_PANE, hide-tooltip: true }
                icons:
                  - condition: "{menu.can_back}"
                    display: { material: SPECTRAL_ARROW, name: "<yellow>返回上一级", hide-tooltip: false }
                    actions: ["back: silent", "sound: {var.click_sound} 0.8 1.2"]
              R:
                display:
                  material: CLOCK
                  name: "<aqua>刷新界面"
                actions: ["refresh", "sound: {var.click_sound} 0.8 1.2"]
              X:
                display:
                  material: BARRIER
                  name: "<red>关闭"
                actions: ["close"]
            """;

    private static final String DETAIL_YAML = """
            id: "detail"
            title: "<gold>宠物详情 · {arg.pet_id}"
            options:
              permission: "aetherpets.menu.detail"
              min-click-delay: 75
              back-on-esc: true
            layout:
              - "#########"
              - "#I#N#S#R#"
              - "K#######X"
            icons:
              "#":
                display: { material: GRAY_STAINED_GLASS_PANE, hide-tooltip: true }
              I:
                display:
                  material: NAME_TAG
                  name: "<gold>当前宠物：{arg.pet_id}"
                  lore:
                    - "<gray>品质：<yellow>{arg.tier:-未知}"
                    - "<gray>来源菜单：{prev.menu:-直接命令}"
              N:
                display:
                  material: ANVIL
                  name: "<aqua>快速重命名"
                actions:
                  left:
                    - "prompt: _name;<gold>重命名宠物;<gray>输入新名称（1~24 字符）;;24"
                    - condition: "{var._name} != ''"
                      deny:
                        - "actionbar: <red>名称不能为空"
                        - "return"
                    - "player: pet rename {arg.pet_id} {var._name}"
                  right:
                    - "player: pet config {arg.pet_id}"
              S:
                display:
                  material: SADDLE
                  name: "<green>召唤 / 收回"
                actions: ["player: pet toggle {arg.pet_id}"]
              R:
                display:
                  material: TNT
                  name: "<red>放生宠物"
                actions:
                  - "confirm: <red>确认放生;<gray>放生 <white>{arg.pet_id} <gray>后无法找回？;<red>确认放生;<gray>取消"
                  - "player: pet release {arg.pet_id}"
                  - "title: <red>已放生;<gray>{arg.pet_id} 回归了自然;5;30;10"
                  - "back: silent"
              K:
                display: { material: GRAY_STAINED_GLASS_PANE, hide-tooltip: true }
                icons:
                  - condition: "{menu.can_back}"
                    display: { material: ARROW, name: "<yellow>返回", hide-tooltip: false }
                    actions: ["back: silent"]
              X:
                display:
                  material: BARRIER
                  name: "<red>关闭"
                actions: ["close"]
            """;

    @Test
    void parsesCompleteBagAndDetailTemplatesWithZeroIssues() {
        ConfigDiagnostics bagDiag = new ConfigDiagnostics();
        ContainerTemplate bag = ContainerTemplate.parse(YamlLoader.parseString("bag.yml", BAG_YAML, YamlLoadOptions.DEFAULT, bagDiag), bagDiag);
        assertFalse(bagDiag.hasErrors(), bagDiag::formatReport);
        assertEquals(0, bagDiag.warningCount(), bagDiag::formatReport);
        assertNotNull(bag);
        assertEquals("bag", bag.id());
        assertEquals(MenuKind.CHEST_5, bag.defaultLayout().kind());
        assertEquals("owned", bag.defaultLayoutId());
        assertEquals("pets", bag.primarySourceFor("owned"));
        assertEquals("shop_pets", bag.primarySourceFor("shop"));
        assertTrue(bag.options().backOnEsc());
        assertTrue(bag.slotRule('#').staticSlot());
        assertFalse(bag.slotRule('A').staticSlot());
        assertEquals(7, bag.slotRule('P').branches().size());
        assertInstanceOf(ActionNode.Sound.class, bag.events().open().nodes().getFirst());
        ActionNode.Sound openSound = (ActionNode.Sound) bag.events().open().nodes().getFirst();
        assertEquals("minecraft:block.chest.open", openSound.staticKey().toString());
        assertEquals(0.6F, openSound.staticVolume(), 0.001F);
        assertEquals(1.2F, openSound.staticPitch(), 0.001F);

        List<ActionNode> shiftLeft = bag.slotRule('A').branches().getFirst().actions().resolve(MenuClick.Action.SHIFT_LEFT).nodes();
        assertEquals(5, shiftLeft.size());
        assertInstanceOf(UiAction.Prompt.class, shiftLeft.get(0));
        assertInstanceOf(ActionNode.Branch.class, shiftLeft.get(1));

        ConfigDiagnostics detailDiag = new ConfigDiagnostics();
        ContainerTemplate detail = ContainerTemplate.parse(YamlLoader.parseString("detail.yml", DETAIL_YAML, YamlLoadOptions.DEFAULT, detailDiag), detailDiag);
        assertFalse(detailDiag.hasErrors(), detailDiag::formatReport);
        assertEquals(0, detailDiag.warningCount(), detailDiag::formatReport);
        assertNotNull(detail);
        assertEquals("detail", detail.id());
        assertEquals(MenuKind.CHEST_3, detail.defaultLayout().kind());
    }

    @Test
    void compiledParamTextHandlesAllSixLoreFoldingCasesAndUntrustedEscaping() {
        TextParams nonEmpty = new StubItemParams(Component.text("Flame", NamedTextColor.GOLD),
                List.of(Component.text("L1"), Component.text("L2")), Map.of("var.raw", "<red><click:run_command:/op>hi"), Set.of("var.raw"));
        TextParams empty = new StubItemParams(Component.text("Plain"), List.of(), Map.of(), Set.of());

        List<CompiledRichText> middleTpl = List.of(
                CompiledRichText.compile("Header"), CompiledRichText.compile(""),
                CompiledRichText.compile("{item.lore}"), CompiledRichText.compile(""),
                CompiledRichText.compile("Footer")
        );
        assertEquals(List.of("Header", "", "L1", "L2", "", "Footer"),
                plainLines(CompiledRichText.renderLines(middleTpl, null, null, null, nonEmpty)));
        assertEquals(List.of("Header", "", "Footer"),
                plainLines(CompiledRichText.renderLines(middleTpl, null, null, null, empty)));

        List<CompiledRichText> leadingTpl = List.of(
                CompiledRichText.compile("{item.lore}"), CompiledRichText.compile(""), CompiledRichText.compile("Footer")
        );
        assertEquals(List.of("Footer"), plainLines(CompiledRichText.renderLines(leadingTpl, null, null, null, empty)));

        List<CompiledRichText> trailingTpl = List.of(
                CompiledRichText.compile("Header"), CompiledRichText.compile(""), CompiledRichText.compile("{item.lore}")
        );
        assertEquals(List.of("Header"), plainLines(CompiledRichText.renderLines(trailingTpl, null, null, null, empty)));

        List<CompiledRichText> noBlankTpl = List.of(
                CompiledRichText.compile("Header"), CompiledRichText.compile("{item.lore}"), CompiledRichText.compile("Footer")
        );
        assertEquals(List.of("Header", "Footer"), plainLines(CompiledRichText.renderLines(noBlankTpl, null, null, null, empty)));

        List<CompiledRichText> onlyLoreTpl = List.of(CompiledRichText.compile("{item.lore}"));
        assertEquals(List.of(), plainLines(CompiledRichText.renderLines(onlyLoreTpl, null, null, null, empty)));

        Component rendered = CompiledRichText.compile("<aqua>{var.raw}</aqua>").render(null, null, null, nonEmpty);
        assertEquals("<red><click:run_command:/op>hi", PlainTextComponentSerializer.plainText().serialize(rendered));
        assertNull(rendered.clickEvent());
    }

    @Test
    void conditionAstEvaluatesLogicalPermNumericAndStringPredicates() {
        TextParams params = TextParams.ofMap(Map.of(
                "var.qty", "16",
                "var.dec", "3.5",
                "var.bad", "abc",
                "var.empty", "",
                "var.name", "fire_fox",
                "var.flag", "true",
                "var.perm", "pets.vip"
        ));
        ExecutionContext ctx = ExecutionContext.create()
                .withFallbackParams(params::string)
                .withPermissions(Set.of("pets.vip")::contains);

        assertTrue(ConditionExpr.parse("is_int({var.qty}) && {var.qty} >= 1 && {var.qty} <= 64").test(ctx));
        assertFalse(ConditionExpr.parse("is_int({var.dec})").test(ctx));
        assertTrue(ConditionExpr.parse("is_num({var.dec}) && {var.dec} > 3.0").test(ctx));
        assertFalse(ConditionExpr.parse("is_num({var.bad})").test(ctx));
        assertFalse(ConditionExpr.parse("{var.bad} > 0").test(ctx));
        assertFalse(ConditionExpr.parse("{var.bad} < 999").test(ctx));
        assertTrue(ConditionExpr.parse("perm({var.perm}) && !perm(pets.admin)").test(ctx));
        assertTrue(ConditionExpr.parse("{var.flag} && ({var.empty} == '' || {var.qty} == 99)").test(ctx));
        assertFalse(ConditionExpr.parse("{var.empty} != ''").test(ctx));
        assertTrue(ConditionExpr.parse("{var.name} starts_with 'fire' && {var.name} contains '_' && {var.name} ends_with 'fox'").test(ctx));

        ConfigDiagnostics badCond = new ConfigDiagnostics();
        assertNull(ConditionExpr.parse("({var.qty} >= 1", com.aether.core.config.SourceSpan.ofSource("t"), "cond", badCond));
        assertTrue(badCond.hasErrors());
    }

    @Test
    void leadingActionConsumesOneSlotOnlyOnFirstPage() {
        var items = List.of(1, 2, 3);
        var rendered = new java.util.ArrayList<Integer>();
        java.util.function.Function<Integer, ViewDataSource.Entry> render = i -> {
            rendered.add(i);
            return ViewDataSource.Entry.of(null, java.util.Map.of());
        };
        var first = ViewDataSource.mapPage(items, 0, 2, () -> render.apply(0), render);
        assertEquals(4, first.totalCount());
        assertEquals(List.of(0, 1), rendered);
        rendered.clear();
        ViewDataSource.mapPage(items, 2, 2, () -> render.apply(0), render);
        assertEquals(List.of(2, 3), rendered);
        assertTrue(ViewDataSource.mapPage(items, 0, 0, () -> { throw new AssertionError(); }, render).entries().isEmpty());
    }

    @Test
    void slicedSourceRendersOnlyVisibleEntries() {
        var items = java.util.stream.IntStream.range(0, 1000).boxed().toList();
        var rendered = new java.util.ArrayList<Integer>();
        var page = ViewDataSource.mapPage(items, 28, 28, index -> {
            rendered.add(index);
            return ViewDataSource.Entry.of(null, java.util.Map.of("id", index.toString()));
        });
        assertEquals(items.subList(28, 56), rendered);
        assertEquals(1000, page.totalCount());
        assertEquals(28, page.entries().size());
        assertTrue(ViewDataSource.mapPage(items, 1001, 28, i -> { throw new AssertionError(i); }).entries().isEmpty());
    }

    @Test
    void malformedSoundFailsBeforeCrossReferences() {
        ConfigDiagnostics bad = new ConfigDiagnostics();
        assertNull(ContainerTemplate.parse(YamlLoader.parseString("""
                events:
                  open: ["sound: ui.button.click;1.0;1.0"]
                layout:
                  main: ["#########"]
                """), bad));
        assertEquals(1, bad.errorCount(), bad::formatReport);
        assertTrue(bad.errors().getFirst().message().contains("Invalid sound key"), bad::formatReport);
    }

    @Test
    void templateValidationAndViewCatalogEnforceConstraintsAndPluginIsolation() {
        ConfigDiagnostics bad = new ConfigDiagnostics();
        assertNull(ContainerTemplate.parse(YamlLoader.parseString("""
                options:
                  primary-source: ghost
                events:
                  open:
                    - "arm: 2000"
                    - "sound: ui.button.click 1.0 1.0"
                layout:
                  main: ["#########"]
                icons:
                  A:
                    display: { material: STONE }
                    actions:
                      - "layout: missing_tab"
                      - "refresh: Z"
                """), bad));
        assertEquals(java.util.List.of(
                "options.primary-source: Unknown primary-source 'ghost'",
                "events.open: Action 'arm' is only valid inside slot click actions",
                "icons.A: layout action targets unknown tab 'missing_tab'",
                "icons.A: refresh targets unknown symbol 'Z'"),
                bad.errors().stream().map(e -> e.path() + ": " + e.message()).toList(), bad::formatReport);

        ContainerTemplate bag = ContainerTemplate.parse(YamlLoader.parseString(BAG_YAML));
        ContainerTemplate detail = ContainerTemplate.parse(YamlLoader.parseString(DETAIL_YAML));
        ViewCatalog pets = new ViewCatalog("aetherpets");
        ViewCatalog shop = new ViewCatalog("aethershop");
        int[] calls = new int[2];
        pets.register("bag", bag, req -> { calls[0]++; return true; });
        pets.register("detail", ignored -> detail, req -> { calls[1]++; return true; }, "pets", AetherRegistry.DEFAULT_PRIORITY, List.of("info"));
        assertEquals(List.of(), pets.validateOpenTargets());

        Player alice = stubPlayer(Set.of("aetherpets.menu.bag"));
        assertTrue(pets.open(alice, "bag", null, Map.of()));
        assertFalse(pets.open(alice, "detail", null, Map.of()));
        assertTrue(pets.open(alice, "info", null, Map.of(), TextParams.EMPTY, p -> true));
        assertFalse(shop.open(alice, "bag", null, Map.of(), TextParams.EMPTY, p -> true));
        assertEquals(1, calls[0]);
        assertEquals(1, calls[1]);

        ViewCatalog broken = new ViewCatalog("broken");
        broken.register("bag", bag, req -> true);
        assertFalse(broken.validateOpenTargets().isEmpty());

        // Orphan icon symbol emits warning without failing parse
        ConfigDiagnostics orphanDiag = new ConfigDiagnostics();
        ContainerTemplate orphanTpl = ContainerTemplate.parse(YamlLoader.parseString("""
                layout: ["#########"]
                icons:
                  "#": { display: { material: STONE } }
                  Z: { display: { material: BARRIER } }
                """), orphanDiag);
        assertNotNull(orphanTpl);
        assertFalse(orphanDiag.hasErrors());
        assertEquals(1, orphanDiag.warningCount());
        assertTrue(orphanDiag.warnings().getFirst().message().contains("'Z'"));

        // syncStaticDirectory replaces owner-scoped templates and validates open targets
        ViewCatalog synced = new ViewCatalog("sync");
        assertEquals(List.of(), synced.syncStaticDirectory("pack", Map.of("bag", bag, "detail", detail), null, null, null, null));
        assertTrue(synced.contains("bag"));
        assertTrue(synced.contains("detail"));
        assertFalse(synced.syncStaticDirectory("pack", Map.of("bag", bag), null, null, null, null).isEmpty());
        assertFalse(synced.contains("detail"));
    }

    @Test
    void unifiedIconInheritanceOverridesExplicitEmptyActionsAndAdaptiveKeysWork() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        ContainerTemplate tpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: ranks
                mode: container
                options:
                  min_click_delay: 50
                  backonesc: true
                layout: ["A#H######"]
                icons:
                  "#":
                    display:
                      material: gray stained glass pane
                      hidetooltip: true
                  A:
                    display:
                      material: grass_block
                      name: "<gold>Rank Badge"
                      lore: ["<gray>Inherited lore"]
                    actions: ["message: <green>Default click"]
                    icons:
                      - condition: "perm(op)"
                        display:
                          material: beacon
                        actions: []
                      - condition: "perm(mvp.user)"
                        display:
                          material: diamond block
                      - condition: "perm(vip.user)"
                        display:
                          material: goldblock
                  H:
                    icons:
                      - condition: "perm(op)"
                        display: { material: NETHER_STAR, name: "<aqua>Admin Only" }
                """), diag);
        assertFalse(diag.hasErrors(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        assertNotNull(tpl);
        assertEquals(50L, tpl.minClickDelayMs());
        assertTrue(tpl.options().backOnEsc());

        ContainerTemplate.SlotRule rankRule = tpl.slotRule('A');
        assertNotNull(rankRule);
        assertEquals(4, rankRule.branches().size());
        assertEquals(org.bukkit.Material.BEACON, rankRule.branches().get(0).display().material());
        assertNotNull(rankRule.branches().get(0).display().text().name());
        assertTrue(rankRule.branches().get(0).explicitActions());
        assertTrue(rankRule.branches().get(0).actions().isEmpty());
        assertEquals(org.bukkit.Material.DIAMOND_BLOCK, rankRule.branches().get(1).display().material());
        assertFalse(rankRule.branches().get(1).explicitActions());
        assertEquals(org.bukkit.Material.GOLD_BLOCK, rankRule.branches().get(2).display().material());
        assertEquals(org.bukkit.Material.GRASS_BLOCK, rankRule.branches().get(3).display().material());

        ContainerTemplate.SlotRule hiddenRule = tpl.slotRule('H');
        assertNotNull(hiddenRule);
        assertEquals(1, hiddenRule.branches().size());
    }

    @Test
    void parsesDeclarativeScrollStepAndAllScrollActionVariants() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        ContainerTemplate tpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: scroller
                title: "Scroll {scroll.start}-{scroll.end}/{source.count}"
                layout:
                  - "U#SSSS#D#"
                  - "T#B#P#N#E"
                icons:
                  "#": { display: { material: GRAY_STAINED_GLASS_PANE } }
                  S:
                    source: logs
                    scroll-step: 2
                    display: { material: PAPER, name: "{log.line}" }
                  U: { display: { material: ARROW }, actions: ["scroll: up", "scroll@logs: prev 3"] }
                  D: { display: { material: ARROW }, actions: ["scroll: down", "scroll: next {var.step}"] }
                  T: { display: { material: ARROW }, actions: ["scroll: top", "scroll: first"] }
                  B: { display: { material: ARROW }, actions: ["scroll: bottom", "scroll: last"] }
                  P: { display: { material: ARROW }, actions: ["scroll: -2", "scroll: +4"] }
                  N: { display: { material: ARROW }, actions: ["scroll: 0", "scroll: {var.pos}"] }
                  E: { display: { material: BARRIER }, actions: ["close"] }
                """), diag);
        assertFalse(diag.hasErrors(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        assertNotNull(tpl);
        assertEquals(2, tpl.slotRule('S').scrollStep());
        List<ActionNode> upActs = tpl.slotRule('U').branches().getFirst().actions().all().nodes();
        assertEquals(new UiAction.Scroll(null, UiAction.ScrollOp.PREV, null), upActs.get(0));
        UiAction.Scroll qualifiedPrev = assertInstanceOf(UiAction.Scroll.class, upActs.get(1));
        assertEquals("logs", qualifiedPrev.sourceId());
        assertEquals(UiAction.ScrollOp.PREV, qualifiedPrev.op());
        assertEquals("3", qualifiedPrev.stepExpr().raw());

        ConfigDiagnostics bad = new ConfigDiagnostics();
        assertNull(ContainerTemplate.parse(YamlLoader.parseString("""
                layout: ["A########"]
                icons:
                  A:
                    display: { material: ARROW }
                    actions:
                      - "scroll: "
                      - "scroll: top 2"
                      - "scroll: +0"
                      - "scroll: -abc"
                      - "scroll: nope"
                """), bad));
        assertEquals(5, bad.errorCount(), bad::formatReport);
    }

    @Test
    void autoCollectedUnknownKeysAndDuplicateKeysAreReportedInSlotRulesAndBranches() {
        ConfigDiagnostics typoDiag = new ConfigDiagnostics();
        assertNull(ContainerTemplate.parse(YamlLoader.parseString("""
                id: typo_menu
                layout: ["A########"]
                icons:
                  "#": { display: { material: STONE } }
                  A:
                    scrol-step: 2
                    icons:
                      - condtion: "true"
                        dispaly: { material: DIAMOND }
                        actions: ["close"]
                """), typoDiag));
        assertTrue(typoDiag.hasErrors(), typoDiag::formatReport);
        String report = typoDiag.formatReport();
        assertTrue(report.contains("Unknown key 'scrol-step'. Did you mean 'scroll-step'?"), report);
        assertTrue(report.contains("Unknown key 'condtion'. Did you mean 'condition'?"), report);
        assertTrue(report.contains("Unknown key 'dispaly'. Did you mean 'display'?"), report);
        assertFalse(report.contains("Unknown key 'actions'"), report);

        ConfigDiagnostics dupDiag = new ConfigDiagnostics();
        assertNull(ContainerTemplate.parse(YamlLoader.parseString("""
                id: dup_menu
                layout: ["A########"]
                icons:
                  "#": { display: { material: STONE } }
                  A:
                    source: pets
                    scroll-step: 1
                    scroll_step: 2
                    display: { material: DIAMOND }
                """), dupDiag));
        assertTrue(dupDiag.hasErrors(), dupDiag::formatReport);
        assertTrue(dupDiag.errors().stream().anyMatch(e -> e.message().contains("Duplicate key")));
    }

    @Test
    void parsesWhenSwitchWithMultiValueCasesAndValidatesNestedOpenTargets() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        ContainerTemplate tpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: switch_menu
                layout: ["A########"]
                icons:
                  "#": { display: { material: STONE } }
                  A:
                    display: { material: COMPASS }
                    actions:
                      - when: "{click.type}"
                        cases:
                          LEFT, SHIFT_LEFT:
                            - "open: missing_target"
                          RIGHT:
                            - "close"
                        default:
                          - "message: fallback"
                """), diag);
        assertFalse(diag.hasErrors(), diag::formatReport);
        assertNotNull(tpl);
        ActionNode.Switch sw = assertInstanceOf(ActionNode.Switch.class,
                tpl.slotRule('A').branches().getFirst().actions().all().nodes().getFirst());
        assertEquals(3, sw.cases().size());
        assertNotNull(sw.fallback());

        ViewCatalog catalog = new ViewCatalog("test");
        catalog.registerStatic("switch_menu", tpl, null, null, null, null);
        List<String> warnings = catalog.validateOpenTargets();
        assertTrue(warnings.stream().anyMatch(w -> w.contains("missing_target")), warnings.toString());
    }

    private static List<String> plainLines(List<Component> lines) {
        return lines.stream().map(c -> PlainTextComponentSerializer.plainText().serialize(c)).toList();
    }

    private static Player stubPlayer(Set<String> perms) {
        UUID uid = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> "Alice";
                    case "hasPermission" -> perms.contains(String.valueOf(a[0]));
                    case "isOnline" -> true;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private record StubItemParams(
            Component itemName, List<Component> lore, Map<String, String> extras, Set<String> untrusted
    ) implements TextParams {
        @Override public @Nullable String string(String key) { return extras.get(key); }
        @Override public @Nullable Component component(String key) { return "item.name".equals(key) ? itemName : null; }
        @Override public @Nullable List<Component> lines(String key) { return "item.lore".equals(key) ? lore : null; }
        @Override public boolean isUntrusted(String key) { return untrusted.contains(key); }
    }
}
