package com.aether.engine.ui.view.dialog;

import com.aether.engine.session.SessionRegistry;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.util.Locale;
import org.junit.jupiter.api.io.TempDir;
import org.bukkit.plugin.Plugin;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayInputStream;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.internal.ViewBridge;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewTemplate;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.dialog.DialogElements.NativeActionKind;
import com.aether.engine.ui.view.dialog.DialogElements.RefKind;
import com.aether.engine.ui.view.dialog.DialogFrame.BooleanInputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.ButtonEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.ItemBodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.NumberRangeInputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.SingleOptionInputEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.TextBodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.TextInputEntry;
import com.aether.engine.ui.view.dialog.DialogTemplate.AfterAction;
import com.aether.engine.ui.view.dialog.DialogTemplate.Kind;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DialogViewTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void parsesAllFiveDialogKindsAutoInferenceAdaptiveKeysAndViewTemplateModeDispatch() {
        ConfigDiagnostics multiDiag = new ConfigDiagnostics();
        ViewTemplate multiView = ViewTemplates.codec().decode(YamlLoader.parseString("pet_form.yml", """
                id: pet_form
                mode: Dialog
                title: "<gold>Pet Studio"
                external_title: "<yellow>Open Pet Studio"
                canclosewithescape: true
                pause: false
                afteraction: close
                columns: 3
                options:
                  permission: "pets.dialog"
                  min_click_delay: 50
                  backonesc: true
                  fallbackmenu: pet_bag
                  lifetime: 5m
                body:
                  intro:
                    type: plainmessage
                    display:
                      contents: ["<gray>Welcome", "<white>Pick a name"]
                      width: 240
                  badge:
                    type: item
                    display:
                      item:
                        material: diamond sword
                        name: "<aqua>Starter Blade"
                      description:
                        contents: "<gray>Preview"
                        width: 180
                      showdecorations: false
                      show_tooltip: true
                      width: 24
                      height: 24
                inputs:
                  pet-name:
                    type: text
                    display:
                      label: "<gold>Name"
                      width: 220
                      labelvisible: true
                      initial: "Fox"
                      maxlength: 24
                      multiline:
                        maxlines: 3
                        height: 80
                  auto-summon:
                    type: toggle
                    display:
                      label: "<green>Auto Summon"
                      initial: "true"
                      ontrue: "yes"
                      on_false: "no"
                  power-level:
                    type: numberrange
                    display:
                      label: "<aqua>Power"
                      start: "1"
                      end: "100"
                      initial: "25"
                      step: "5"
                      labelformat: "options.generic_value"
                  pet-tier:
                    type: singleoption
                    display:
                      label: "<yellow>Tier"
                      options:
                        - id: common
                          display: "<gray>Common"
                          initial: true
                        - id: mythic
                          display: "<gold>Mythic"
                buttons:
                  save:
                    display:
                      label: "<green>Save"
                      tooltip: ["<gray>Apply changes"]
                      width: 160
                    actions: ["message: <green>Saved {input.pet_name}"]
                  docs:
                    display: { label: "<aqua>Docs" }
                    actions: ["open_url: https://example.com/pets"]
                  copy_id:
                    display: { label: "<gray>Copy" }
                    actions: ["copy: pet_01"]
                  cmd_macro:
                    display: { label: "<gold>Macro" }
                    actions: ["command_template: /pet rename $(pet_name)"]
                exitaction:
                  display: { label: "<red>Cancel" }
                """, YamlLoadOptions.DEFAULT, multiDiag), multiDiag);
        assertFalse(multiDiag.hasErrors(), multiDiag::formatReport);
        assertEquals(0, multiDiag.warningCount(), multiDiag::formatReport);
        DialogTemplate multi = assertInstanceOf(DialogTemplate.class, multiView);
        assertEquals(Kind.MULTI_ACTION, multi.defaultPage().resolvedKind());
        assertEquals(3, multi.defaultPage().columns());
        assertEquals(300L, multi.options().lifetimeSeconds());
        assertEquals("pet_bag", multi.fallbackMenuId());
        assertEquals(2, multi.defaultPage().bodies().size());
        assertEquals(4, multi.defaultPage().inputs().size());
        assertEquals("pet_name", multi.defaultPage().inputs().get(0).key());
        assertEquals(4, multi.defaultPage().buttons().size());
        assertNotNull(multi.defaultPage().exitAction());

        // Confirmation auto-inferred
        DialogTemplate confirm = DialogTemplate.parse(YamlLoader.parseString("""
                id: confirm_del
                mode: dialog
                title: "<red>Delete?"
                body: ["<gray>Are you sure?"]
                yes:
                  display: { label: "<red>Yes" }
                  actions: ["player: confirm_yes", "close: silent"]
                no:
                  display: { label: "<gray>No" }
                  actions: ["close: silent"]
                """));
        assertEquals(Kind.CONFIRMATION, confirm.defaultPage().resolvedKind());

        // Notice auto-inferred
        DialogTemplate notice = DialogTemplate.parse(YamlLoader.parseString("""
                id: notice_info
                title: "<gold>Announcement"
                body:
                  line: "<white>Maintenance tonight"
                action:
                  display: { label: "<green>OK" }
                """));
        assertEquals(Kind.NOTICE, notice.defaultPage().resolvedKind());

        // Dialog list auto-inferred
        DialogTemplate list = DialogTemplate.parse(YamlLoader.parseString("""
                id: hub_list
                title: "<gold>Dialogs"
                columns: 2
                button-width: 180
                dialogs:
                  - "dialog: pet_form"
                  - "registry: minecraft:quick_actions"
                  - "tag: minecraft:pause_screen_additions"
                """));
        assertEquals(Kind.DIALOG_LIST, list.defaultPage().resolvedKind());
        assertEquals(RefKind.DIALOG, list.defaultPage().dialogs().get(0).kind());
        assertEquals(RefKind.REGISTRY, list.defaultPage().dialogs().get(1).kind());
        assertEquals(RefKind.TAG, list.defaultPage().dialogs().get(2).kind());

        // Server links explicit
        DialogTemplate links = DialogTemplate.parse(YamlLoader.parseString("""
                id: links
                type: server_links
                title: "<aqua>Links"
                columns: 2
                button_width: 160
                """));
        assertEquals(Kind.SERVER_LINKS, links.defaultPage().resolvedKind());

        // ViewTemplates.codec() also dispatches Container mode (default and alias 'menu') cleanly
        ViewTemplate containerView = ViewTemplates.codec().decode(YamlLoader.parseString("""
                id: container_demo
                mode: menu
                layout: ["#########"]
                icons:
                  "#": { display: { material: STONE } }
                """), new ConfigDiagnostics());
        assertInstanceOf(ContainerTemplate.class, containerView);
    }

    @Test
    void validatesNativeInvariantsConflictsAndForbiddenDialogActions() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        assertNull(DialogTemplate.parse(YamlLoader.parseString("""
                id: bad
                pause: true
                after-action: none
                inputs:
                  pet-name:
                    type: text
                    display:
                      label: "Name"
                      initial: "too_long_value"
                      max-length: 4
                  pet_name:
                    type: text
                    display: { label: "Dup" }
                  bad_slider:
                    type: number_range
                    display:
                      label: "Bad"
                      start: "10"
                      end: "5"
                      step: "0"
                  bad_opts:
                    type: single_option
                    display:
                      label: "DupInit"
                      options:
                        - { id: a, initial: true }
                        - { id: b, initial: true }
                buttons:
                  b1:
                    display: { label: "Mixed" }
                    actions: ["url: https://example.com", "message: hi"]
                  b2:
                    display: { label: "BadUrl" }
                    actions: ["url: javascript:alert(1)"]
                  b3:
                    display: { label: "BadMacro" }
                    actions: ["command_template: /say $(bad-key)"]
                  b4:
                    display: { label: "ArmNotAllowed" }
                    actions: ["arm: 2000", "layout: missing_page"]
                """), diag));
        assertTrue(diag.errorCount() >= 8, diag::formatReport);
    }

    @Test
    void exercisesConditionalInheritanceFormDraftValidationUntrustedEscapingAndMultiLayoutWizard() {
        DialogTemplate tpl = DialogTemplate.parse(YamlLoader.parseString("""
                id: rename_wizard
                mode: dialog
                title:
                  step1: "<gold>Rename Step 1 ({var.step_note})"
                  step2: "<green>Confirm Name: {input.pet_name}"
                vars:
                  step_note: "Enter 2-12 chars"
                events:
                  open: ["sound: minecraft:ui.button.click 0.5 1.0"]
                  cancel: ["message: <gray>cancelled"]
                layouts:
                  step1:
                    body:
                      banner:
                        type: plain_message
                        display:
                          contents: "<gray>Default Banner"
                          width: 240
                        body:
                          - condition: "perm(pets.vip)"
                            display:
                              contents: "<gold>VIP Banner"
                      admin_note:
                        body:
                          - condition: "perm(pets.admin)"
                            display: { contents: "<red>Admin Panel" }
                      preview:
                        type: item
                        display:
                          item: { material: NAME_TAG, name: "<aqua>Tag" }
                          description: "<gray>Item preview"
                    inputs:
                      pet_name:
                        type: text
                        display:
                          label: "<white>New Name"
                          width: 200
                          initial: "DefaultPet"
                          max-length: 32
                        inputs:
                          - condition: "perm(pets.vip)"
                            display:
                              max-length: 64
                      notify:
                        type: boolean
                        display:
                          label: "<gray>Notify"
                          initial: "false"
                          on-true: "ON"
                          on-false: "OFF"
                      power:
                        type: number_range
                        display:
                          label: "<aqua>Power"
                          start: "1"
                          end: "10"
                          initial: "5"
                          step: "1"
                      tier:
                        type: single_option
                        display:
                          label: "<yellow>Tier"
                          options:
                            - { id: silver, display: "Silver", initial: true }
                            - { id: gold, display: "Gold" }
                    buttons:
                      next:
                        display:
                          label: "<green>Next"
                          width: 150
                        actions:
                          - condition: "{input.pet_name} != '' && {input.pet_name} != 'bad'"
                            deny:
                              - "actionbar: <red>Invalid: {input.pet_name}"
                              - "return"
                          - "layout: step2"
                        buttons:
                          - condition: "perm(pets.vip)"
                            display:
                              label: "<gold>VIP Next"
                      locked:
                        display: { label: "<gray>Locked" }
                        actions: ["message: should_not_run"]
                        buttons:
                          - condition: "perm(pets.vip)"
                            display: { label: "<gray>Disabled for VIP" }
                            actions: []
                    exit-action:
                      display: { label: "<red>Back" }
                  step2:
                    body:
                      summary: "<white>Name={input.pet_name} Notify={input.notify} Power={input.power} Tier={input.tier}"
                    buttons:
                      apply:
                        display: { label: "<green>Confirm" }
                        actions:
                          - "player: pet rename {input.pet_name} {input.notify} {input.power} {input.tier}"
                          - "close: silent"
                      prev:
                        display: { label: "<yellow>Back to Step 1" }
                        actions: ["layout: step1"]
                """));

        Player vip = stubPlayer("Alice", Set.of("pets.vip"));
        DialogTestBridge bridge = new DialogTestBridge();
        DialogSession session = DialogView.of(tpl).openWithBridge(vip, bridge, bridge::showDialogFrame);
        assertNotNull(session);
        assertEquals(List.of("minecraft:ui.button.click:0.5:1.0"), bridge.sounds);

        DialogFrame f1 = bridge.requireFrame();
        assertEquals("Rename Step 1 (Enter 2-12 chars)", plain(f1.title()));
        assertEquals(AfterAction.WAIT_FOR_RESPONSE, f1.afterAction());
        // Conditional body inheritance: banner overrode contents while inheriting width=240; admin_note hidden; preview item shown
        assertEquals(2, f1.bodies().size());
        TextBodyEntry banner = assertInstanceOf(TextBodyEntry.class, f1.bodies().get(0));
        assertEquals("VIP Banner", plain(banner.contents()));
        assertEquals(240, banner.width());
        assertInstanceOf(ItemBodyEntry.class, f1.bodies().get(1));

        // Conditional input inheritance: pet_name inherited label/width/initial while overriding maxLength=64
        TextInputEntry nameIn = assertInstanceOf(TextInputEntry.class, f1.inputs().get(0));
        assertEquals(64, nameIn.maxLength());
        assertEquals("DefaultPet", nameIn.initial());
        assertInstanceOf(BooleanInputEntry.class, f1.inputs().get(1));
        assertInstanceOf(NumberRangeInputEntry.class, f1.inputs().get(2));
        assertInstanceOf(SingleOptionInputEntry.class, f1.inputs().get(3));

        // Conditional button inheritance + explicit empty actions override
        assertEquals("VIP Next", plain(f1.buttons().get(0).label()));
        assertEquals(150, f1.buttons().get(0).width());
        assertNotNull(f1.buttons().get(0).serverClick());
        assertEquals("Disabled for VIP", plain(f1.buttons().get(1).label()));
        assertNull(f1.buttons().get(1).serverClick());

        // Submit invalid input with MiniMessage tag -> untrusted escaped, validation fails, draft preserved on seamless re-render!
        bridge.advanceMillis(200);
        bridge.clickButton("next", Map.of("pet_name", "bad", "notify", "ON", "power", "8", "tier", "gold"));
        assertEquals(List.of("Invalid: bad"), bridge.actionBars);
        assertEquals("step1", session.activeLayoutId());
        DialogFrame f1Draft = bridge.requireFrame();
        assertEquals("bad", assertInstanceOf(TextInputEntry.class, f1Draft.inputs().get(0)).initial());
        assertTrue(assertInstanceOf(BooleanInputEntry.class, f1Draft.inputs().get(1)).initial());
        assertEquals(8.0F, assertInstanceOf(NumberRangeInputEntry.class, f1Draft.inputs().get(2)).initial());
        assertTrue(assertInstanceOf(SingleOptionInputEntry.class, f1Draft.inputs().get(3)).options().get(1).initial());

        // Submit valid untrusted MiniMessage text -> transitions to step2 cleanly without tag injection
        bridge.advanceMillis(200);
        bridge.clickButton("next", Map.of("pet_name", "<red>Fox", "notify", "ON", "power", "8", "tier", "gold"));
        assertEquals("step2", session.activeLayoutId());
        DialogFrame f2 = bridge.requireFrame();
        assertEquals("Confirm Name: <red>Fox", plain(f2.title()));
        assertEquals("Name=<red>Fox Notify=ON Power=8 Tier=gold", plain(assertInstanceOf(TextBodyEntry.class, f2.bodies().getFirst()).contents()));

        // Confirm runs player command and closes
        bridge.advanceMillis(200);
        bridge.clickButton("apply", Map.of());
        assertEquals(List.of("pet rename <red>Fox ON 8 gold"), bridge.playerCommands);
        assertTrue(session.isClosed());
        assertEquals(1, bridge.closeDialogCalls);
    }

    @Test
    void exercisesDynamicSourcesPaginationNativeActionsNonSeamlessFallbackAndChestDialogNavHub() {
        ContainerTemplate chestHub = ContainerTemplate.parse(YamlLoader.parseString("""
                id: pet_hub
                title: "Chest Hub"
                layout: ["D########"]
                icons:
                  "#": { display: { material: STONE } }
                  D: { display: { material: BOOK, name: "Open Dialog" }, actions: ["open: silent pet_browser"] }
                """));
        DialogTemplate browserDlg = DialogTemplate.parse(YamlLoader.parseString("""
                id: pet_browser
                mode: dialog
                title: "Pets p{page.current}/{page.total} ({source.count})"
                options:
                  min-click-delay: 0
                  back-on-esc: true
                  fallback-menu: pet_hub
                inputs:
                  choice:
                    type: single_option
                    source: pets
                    display: { label: "Pick" }
                buttons:
                  pet_item:
                    source: pets
                    per-page: 2
                    scroll-step: 1
                    display: { label: "{pet.name} #{slot.global_number}" }
                    actions: ["message: picked {pet.name}"]
                    buttons:
                      - condition: "!{slot.has_item}"
                        display: { label: "No Pets" }
                  next_page:
                    display: { label: "Next" }
                    actions: ["page: next"]
                  scroll_down:
                    display: { label: "Down" }
                    actions: ["scroll: down"]
                  filter_fox:
                    display: { label: "Only Fox" }
                    actions: ["filter: query fox"]
                  open_url_btn:
                    display: { label: "Wiki" }
                    actions: ["url: https://example.com"]
                exit-action:
                  display: { label: "Back" }
                """));

        List<Entry> data = List.of(
                Entry.of(null, Map.of("id", "fox1", "pet.name", "FireFox")),
                Entry.of(null, Map.of("id", "wolf1", "pet.name", "IceWolf")),
                Entry.of(null, Map.of("id", "fox2", "pet.name", "SnowFox"))
        );
        ViewDataSource petSource = ViewDataSource.syncFiltered(ctx -> data,
                (e, f) -> !f.hasQuery() || e.params().string("pet.name").toLowerCase().contains(f.query().toLowerCase()));

        Player alice = stubPlayer("Alice", Set.of());
        DialogTestBridge bridge = new DialogTestBridge();
        ViewNavHub navHub = new ViewNavHub(SessionRegistry.forStandalone());
        ViewCatalog catalog = new ViewCatalog("pets");
        DialogSession[] dlgRef = new DialogSession[1];
        boolean[] dialogSupport = {true};
        int[] hubOpenCount = {0};
        catalog.register("pet_hub", chestHub, req -> {
            hubOpenCount[0]++;
            navHub.push(req.viewer().getUniqueId(), new ViewNavHub.NavFrame(
                    new PrevSnapshot(req.qualifiedId(), "default", 1, req.args(), Map.of()),
                    () -> hubOpenCount[0]++
            ));
            return true;
        });
        catalog.register("pet_browser", browserDlg, req -> {
            dlgRef[0] = DialogView.of(browserDlg).catalog(catalog).navHub(navHub).menuId(req.qualifiedId())
                    .source("pets", petSource).dialogSupported(p -> dialogSupport[0])
                    .openWithBridge(req.viewer(), bridge, bridge::showDialogFrame);
            return dlgRef[0] != null;
        });
        assertEquals(List.of(), catalog.validateOpenTargets());

        // 1. Open container hub -> transition via catalog to Dialog!
        assertTrue(catalog.open(alice, "pet_hub", null, Map.of()));
        assertEquals(1, hubOpenCount[0]);
        assertTrue(catalog.open(alice, "pet_browser", null, Map.of()));
        assertNotNull(dlgRef[0]);
        assertEquals(2, navHub.depth(alice.getUniqueId()));

        DialogFrame page1 = bridge.requireFrame();
        assertEquals("Pets p1/2 (3)", plain(page1.title()));
        SingleOptionInputEntry dynSelect = assertInstanceOf(SingleOptionInputEntry.class, page1.inputs().getFirst());
        assertEquals(2, dynSelect.options().size());
        assertEquals("FireFox #1", plain(page1.buttons().get(0).label()));
        assertEquals("IceWolf #2", plain(page1.buttons().get(1).label()));
        ButtonEntry wikiBtn = page1.buttons().stream().filter(b -> "open_url_btn".equals(b.id())).findFirst().orElseThrow();
        assertEquals(NativeActionKind.URL, wikiBtn.nativeClick().kind());
        assertEquals("https://example.com", wikiBtn.nativeClick().value());

        // 2. Scroll by 1 step, then paginate to page 2, then filter to 'fox'
        bridge.clickButton("scroll_down", Map.of());
        assertEquals("IceWolf #2", plain(bridge.requireFrame().buttons().get(0).label()));
        assertEquals("SnowFox #3", plain(bridge.requireFrame().buttons().get(1).label()));

        bridge.clickButton("next_page", Map.of());
        assertEquals("Pets p2/2 (3)", plain(bridge.requireFrame().title()));
        assertEquals("SnowFox #3", plain(bridge.requireFrame().buttons().get(0).label()));

        bridge.clickButton("filter_fox", Map.of());
        assertEquals("Pets p1/1 (2)", plain(bridge.requireFrame().title()));
        assertEquals("FireFox #1", plain(bridge.requireFrame().buttons().get(0).label()));
        assertEquals("SnowFox #2", plain(bridge.requireFrame().buttons().get(1).label()));

        // 3. Click exit-action with back-on-esc=true -> pops back to container hub!
        bridge.clickExit(Map.of());
        assertTrue(dlgRef[0].isClosed());
        assertEquals(2, hubOpenCount[0]);
        assertEquals(1, navHub.depth(alice.getUniqueId()));

        // 4. Fallback-menu degradation when dialogSupported returns false
        dialogSupport[0] = false;
        assertNull(DialogView.of(browserDlg).catalog(catalog).navHub(navHub)
                .dialogSupported(p -> false).openWithBridge(alice, bridge, bridge::showDialogFrame));
        assertEquals(3, hubOpenCount[0]);

        // 5. Non-seamless CLOSE dialog closes session cleanly after server action without re-opening
        DialogTemplate closeDlg = DialogTemplate.parse(YamlLoader.parseString("""
                id: one_shot
                after-action: close
                options: { seamless: false, min-click-delay: 0 }
                buttons:
                  ok:
                    display: { label: "Done" }
                    actions: ["message: done"]
                """));
        DialogSession oneShot = DialogView.of(closeDlg).openWithBridge(alice, bridge, bridge::showDialogFrame);
        assertNotNull(oneShot);
        assertEquals(AfterAction.CLOSE, bridge.requireFrame().afterAction());
        bridge.clickButton("ok", Map.of());
        assertEquals(List.of("done"), bridge.messages);
        assertTrue(oneShot.isClosed());

        // 6. ViewCatalog.validateOpenTargets flags missing fallback-menu and dialog_list targets; valid dialog_list renders inlineDialogs
        DialogTemplate hubList = DialogTemplate.parse(YamlLoader.parseString("""
                id: hub_list
                title: "Dialog Hub"
                dialogs:
                  - "dialog: one_shot"
                  - "dialog: missing_dlg"
                """));
        ViewCatalog listCat = new ViewCatalog("list");
        listCat.register("one_shot", closeDlg, req -> true);
        listCat.register("hub_list", hubList, req -> true);
        List<String> listWarnings = listCat.validateOpenTargets();
        assertTrue(listWarnings.stream().anyMatch(w -> w.contains("missing_dlg")));
        DialogSession listSession = DialogView.of(hubList).catalog(listCat).openWithBridge(alice, bridge, bridge::showDialogFrame);
        assertNotNull(listSession);
        DialogFrame inlineChild = bridge.requireFrame().inlineDialogs().get("one_shot");
        assertNotNull(inlineChild);
        assertEquals("Done", plain(inlineChild.buttons().getFirst().label()));

        ViewCatalog badCat = new ViewCatalog("bad");
        badCat.register("pet_browser", browserDlg, req -> true);
        assertTrue(badCat.validateOpenTargets().stream().anyMatch(w -> w.contains("fallback-menu")));
    }

    @Test
    void autoCollectedUnknownKeysAndDuplicateAdaptiveKeysAreReportedAcrossDialogLevels() {
        // Single-page typo on root + button rule + branch missing display with typo (actions must NOT falsely warn)
        ConfigDiagnostics singleDiag = new ConfigDiagnostics();
        assertNull(DialogTemplate.parse(YamlLoader.parseString("""
                id: typo_dlg
                buton-width: 180
                buttons:
                  ok:
                    scrol-step: 2
                    buttons:
                      - condition: "true"
                        dispaly: { label: "OK" }
                        actions: ["close"]
                """), singleDiag));
        assertTrue(singleDiag.hasErrors(), singleDiag::formatReport);
        String singleReport = singleDiag.formatReport();
        assertTrue(singleReport.contains("Unknown key 'buton-width'. Did you mean 'button-width'?"), singleReport);
        assertTrue(singleReport.contains("Unknown key 'scrol-step'. Did you mean 'scroll-step'?"), singleReport);
        assertTrue(singleReport.contains("Unknown key 'dispaly'. Did you mean 'display'?"), singleReport);
        assertFalse(singleReport.contains("Unknown key 'actions'"), singleReport);

        // Multi-layout dialog flags ignored top-level page keys and root-only keys inside a child layout
        ConfigDiagnostics multiDiag = new ConfigDiagnostics();
        assertNotNull(DialogTemplate.parse(YamlLoader.parseString("""
                id: multi_warn
                body: ["ignored top-level body"]
                layouts:
                  main:
                    colums: 2
                    options: {}
                    buttons:
                      go:
                        display: { label: "Go" }
                """), multiDiag));
        assertFalse(multiDiag.hasErrors(), multiDiag::formatReport);
        String multiReport = multiDiag.formatReport();
        assertTrue(multiReport.contains("Unknown key 'body'"), multiReport);
        assertTrue(multiReport.contains("Unknown key 'colums'. Did you mean 'columns'?"), multiReport);
        assertTrue(multiReport.contains("Unknown key 'options'"), multiReport);

        // Duplicate adaptive keys on root fail parsing
        ConfigDiagnostics dupDiag = new ConfigDiagnostics();
        assertNull(DialogTemplate.parse(YamlLoader.parseString("""
                id: dup_dlg
                button-width: 120
                button_width: 160
                body: ["hi"]
                """), dupDiag));
        assertTrue(dupDiag.hasErrors());
        assertTrue(dupDiag.errors().stream().anyMatch(e -> e.message().contains("Duplicate key")));
    }

    @Test
    void viewCatalogCustomPermissionCheckerOverridesViewerPermissionForStaticDialog() {
        DialogTemplate tpl = DialogTemplate.parse(YamlLoader.parseString("""
                id: vip_dialog
                title: "VIP {arg.who}"
                options:
                  permission: "vip.dialog"
                body: ["Welcome"]
                """));
        Player alice = stubPlayer("Alice", Set.of());
        DialogTestBridge bridge = new DialogTestBridge();
        ViewCatalog catalog = new ViewCatalog("shop");
        catalog.register("vip_dlg", tpl, req -> {
            DialogView view = DialogView.from(req);
            return view.openWithBridge(req.viewer(), bridge, bridge::showDialogFrame) != null;
        });

        AtomicInteger checks = new AtomicInteger();
        assertTrue(catalog.open(alice, "vip_dlg", null, Map.of("who", "Alice"), TextParams.EMPTY, perm -> {
            checks.incrementAndGet();
            return "vip.dialog".equals(perm);
        }));
        assertEquals(1, checks.get());
        assertEquals("VIP Alice", plain(bridge.requireFrame().title()));

        assertFalse(catalog.open(alice, "vip_dlg", null, Map.of("who", "Bob"), TextParams.EMPTY, perm -> {
            checks.incrementAndGet();
            return false;
        }));
        assertEquals(2, checks.get());
        assertFalse(catalog.open(alice, "vip_dlg", null, Map.of()));
    }

    @Test
    void localizedDialogsPublishPermissionsAndRichContentTogether(@TempDir Path dir) throws Exception {
        String layout = "id: panel\nmode: dialog\ntitle: '${name} {dialog.detail}'\noptions: {permission: first}\nbody: [ok]\n";
        Plugin owner = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, method, args) -> switch (method.getName()) {
                    case "getName" -> "Example";
                    case "getDataPath" -> dir;
                    case "getResource" -> switch ((String) args[0]) {
                        case "lang/en_us/views.yml" -> new ByteArrayInputStream("name: Edit".getBytes(StandardCharsets.UTF_8));
                        case "lang/zh_cn/views.yml" -> new ByteArrayInputStream("name: 编辑".getBytes(StandardCharsets.UTF_8));
                        case "views/dialogs/panel.yml" -> new ByteArrayInputStream(layout.getBytes(StandardCharsets.UTF_8));
                        case "views/dialogs/other.yml" -> new ByteArrayInputStream(layout.replace("id: panel", "id: other")
                                .getBytes(StandardCharsets.UTF_8));
                        default -> null;
                    };
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var viewer = stubPlayer("Alice", Set.of("first"));
        var bridge = new DialogTestBridge();
        var catalog = new ViewCatalog("test");
        try (var scope = new ResourceScope(ex -> { throw new AssertionError(ex); })) {
            var views = ViewTemplates.registerLocalized(catalog, owner, scope, req -> {
                assertInstanceOf(DialogTemplate.class, req.template());
                return DialogView.from(req)
                        .openWithBridge(req.viewer(), bridge, bridge::showDialogFrame) != null;
            }, "panel", "other");
            var params = TextParams.ofComponents(Map.of("dialog.detail", Component.text("<red>")));
            assertFalse(catalog.open(viewer, "panel", "missing", Map.of(), params, null));
            assertTrue(catalog.open(viewer, "panel", null, Map.of(), params, null));
            assertEquals("Edit <red>", plain(bridge.requireFrame().title()));
            Path file = dir.resolve("views/dialogs/panel.yml");
            Files.writeString(file, layout.replace("first", "second").replace("{dialog.detail}", "updated"));
            var prepared = views.prepareReload();
            assertEquals("first", catalog.viewTemplate("panel", viewer).permission());
            prepared.commit();
            assertFalse(catalog.open(viewer, "panel", null, Map.of()));
            assertTrue(catalog.open(viewer, "panel", null, Map.of(), params, "second"::equals));
            assertEquals("Edit updated", plain(bridge.requireFrame().title()));
            prepared.rollback();
            Files.writeString(dir.resolve("views/dialogs/other.yml"), "mode: invalid");
            assertThrows(RuntimeException.class, views::prepareReload);
            assertTrue(catalog.open(viewer, "panel", null, Map.of(), params, null));
            assertEquals("Edit <red>", plain(bridge.requireFrame().title()));
        }
        assertFalse(catalog.contains("panel"));
        assertFalse(catalog.contains("other"));
    }

    private static String plain(Component c) {
        return PlainTextComponentSerializer.plainText().serialize(c);
    }

    private static Player stubPlayer(String name, Set<String> perms) {
        UUID uid = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> name;
                    case "locale" -> Locale.UK;
                    case "hasPermission" -> perms.contains(String.valueOf(a[0]));
                    case "isOnline" -> true;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static final class DialogTestBridge implements ViewBridge {
        final List<String> playerCommands = new ArrayList<>();
        final List<String> consoleCommands = new ArrayList<>();
        final List<String> messages = new ArrayList<>();
        final List<String> actionBars = new ArrayList<>();
        final List<String> sounds = new ArrayList<>();
        int closeDialogCalls;
        long nowNanos = 1_000_000_000L;
        @Nullable DialogFrame currentFrame;
        @Nullable TestChestSession activeChest;
        @Nullable Runnable activeChestClose;

        @Override
        public MenuSession open(Player viewer, MenuScreen screen, Runnable onClose) {
            if (activeChest != null && !activeChest.closed) {
                activeChest.closed = true;
                if (activeChestClose != null) activeChestClose.run();
            }
            activeChest = new TestChestSession(viewer, screen.size(), plain(screen.title()));
            activeChestClose = onClose;
            return activeChest;
        }

        @Override
        public @Nullable ItemStack renderItem(
                ItemSpec spec, @Nullable Entry entry, @Nullable ItemRegistry items,
                @Nullable PlaceholderService ph, Player viewer, TextParams params
        ) {
            if (spec.isAir()) return null;
            return new StubItem(spec.material());
        }

        @Override public void runPlayerCommand(Player v, String cmd) { playerCommands.add(cmd); }
        @Override public void runConsoleCommand(String cmd) { consoleCommands.add(cmd); }
        @Override public void runOnEntity(Player v, Runnable task) { task.run(); }
        @Override public void deferOnEntity(Player v, Runnable task) { task.run(); }
        @Override public void runOnEntityDelayed(Player v, long ticks, Runnable task) { task.run(); }
        @Override public void showPrompt(Player v, Component t, Component l, String i, int m, Consumer<String> ok, Runnable c) {}
        @Override public void showConfirm(Player v, Component t, Component b, Component okL, Component cL, Runnable ok, Runnable c) {}
        void showDialogFrame(Player viewer, DialogFrame frame) { this.currentFrame = frame; }
        @Override public void closeDialog(Player viewer) { closeDialogCalls++; }
        @Override public net.kyori.adventure.text.event.ClickEvent<?> createCallbackClick(Consumer<Player> h, java.time.Duration d) {
            return net.kyori.adventure.text.event.ClickEvent.runCommand("/__test_callback");
        }
        @Override public void sendMessage(Player v, Component msg) { messages.add(plain(msg)); }
        @Override public void sendActionBar(Player v, Component msg) { actionBars.add(plain(msg)); }
        @Override public void showTitle(Player v, Component t, Component s, int in, int stay, int out) {}
        @Override public void playSound(Player v, Key key, float vol, float pitch) { sounds.add(key.asString() + ":" + vol + ":" + pitch); }
        @Override public long nanoTime() { return nowNanos; }
        @Override public boolean isOnline(Player viewer) { return viewer.isOnline(); }

        void advanceMillis(long ms) { nowNanos += ms * 1_000_000L; }

        DialogFrame requireFrame() {
            assertNotNull(currentFrame);
            return currentFrame;
        }

        void clickButton(String id, Map<String, String> inputs) {
            DialogFrame f = requireFrame();
            ButtonEntry btn = f.buttons().stream().filter(b -> id.equals(b.id())).findFirst().orElseThrow();
            assertNotNull(btn.serverClick(), "Button " + id + " has no serverClick");
            btn.serverClick().accept(stubPlayer("Alice", Set.of()), inputs);
        }

        void clickExit(Map<String, String> inputs) {
            DialogFrame f = requireFrame();
            assertNotNull(f.exitAction());
            assertNotNull(f.exitAction().serverClick());
            f.exitAction().serverClick().accept(stubPlayer("Alice", Set.of()), inputs);
        }

        void clickChest(int slot) {
            assertNotNull(activeChest);
            Consumer<MenuClick> h = activeChest.handlers.get(slot);
            assertNotNull(h);
            h.accept(new MenuClick(activeChest.viewer, activeChest, slot, MenuClick.Action.LEFT, -1, true));
        }

        String currentChestTitle() { return activeChest != null ? activeChest.title : ""; }
    }

    private static final class TestChestSession implements MenuSession {
        final Player viewer;
        final @Nullable ItemStack[] items;
        final Map<Integer, Consumer<MenuClick>> handlers = new HashMap<>();
        String title;
        boolean closed;

        TestChestSession(Player viewer, int size, String title) {
            this.viewer = viewer;
            this.items = new ItemStack[size];
            this.title = title;
        }

        @Override public Player viewer() { return viewer; }
        @Override public int size() { return items.length; }
        @Override public boolean isClosed() { return closed; }
        @Override public void updateSlot(int slot, @Nullable ItemStack item) { items[slot] = item; }
        @Override public void setSlot(int slot, @Nullable ItemStack item, @Nullable Consumer<MenuClick> onClick) {
            items[slot] = item;
            if (onClick != null) handlers.put(slot, onClick);
            else handlers.remove(slot);
        }
        @Override public void setAsyncSlot(int slot, @Nullable ItemStack p, CompletableFuture<@Nullable ItemStack> f, @Nullable Consumer<MenuClick> c) { setSlot(slot, p, c); }
        @Override public void invalidateAsyncSlot(int slot) {}
        @Override public void invalidateAllAsyncSlots() {}
        @Override public void runSlotGuarded(int slot, @Nullable ItemStack o, CompletableFuture<?> t, @Nullable ItemStack r) {}
        @Override public void updateTitle(Component newTitle) { title = plain(newTitle); }
        @Override public @Nullable ItemStack stagingItem(int slot) { return null; }
        @Override public List<ItemStack> drainStagingItems() { return List.of(); }
        @Override public void broadcastChanges() {}
        @Override public void close() { closed = true; }
    }

    private static final class StubItem extends ItemStack {
        private final Material material;

        StubItem(Material material) {
            super();
            this.material = material;
        }

        @Override public Material getType() { return material; }
        @Override public boolean isEmpty() { return false; }
        @Override public int getAmount() { return 1; }
    }

    @Test void inlineReopenRetainsNewDialogAndRejectsPreviousFrame() {
        var player = stubPlayer("Alice", Set.of());
        var bridge = new DialogTestBridge();
        var hub = new ViewNavHub(SessionRegistry.forStandalone());
        var catalog = new ViewCatalog("shop");
        int[] invokes = {0};
        catalog.register("submit", null, req -> {
            invokes[0]++;
            return hub.reopenTop(req.viewer().getUniqueId());
        });
        var template = DialogTemplate.parse(YamlLoader.parseString("""
                id: amount
                after-action: wait_for_response
                options: { seamless: true, min-click-delay: 0 }
                buttons:
                  submit:
                    display: { label: "submit" }
                    actions: ["open: submit"]
                """));
        var session = DialogView.of(template).navHub(hub).catalog(catalog).menuId("shop:amount")
                .openWithBridge(player, bridge, bridge::showDialogFrame);
        assertNotNull(session);
        var old = bridge.requireFrame().buttons().getFirst().serverClick();
        assertNotNull(old);
        old.accept(player, Map.of());
        assertEquals(1, invokes[0]);
        assertFalse(session.isClosed());
        old.accept(player, Map.of());
        assertEquals(1, invokes[0]);
        bridge.clickButton("submit", Map.of());
        assertEquals(2, invokes[0]);
        assertEquals(1, hub.depth(player.getUniqueId()));
        assertEquals(0, bridge.closeDialogCalls);
    }
}
