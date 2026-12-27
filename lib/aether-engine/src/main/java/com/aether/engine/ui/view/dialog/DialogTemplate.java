package com.aether.engine.ui.view.dialog;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ActionProgram;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.RegistryHub;
import com.aether.core.registry.RegistryKey;
import com.aether.engine.ui.view.internal.ViewParseSupport;
import com.aether.engine.ui.view.internal.ViewSourceStore;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.view.core.UiAction;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.dialog.DialogElements.BodyBranch;
import com.aether.engine.ui.view.dialog.DialogElements.BodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRule;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonBranch;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonRule;
import com.aether.engine.ui.view.dialog.DialogElements.CustomBodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.DialogRef;
import com.aether.engine.ui.view.dialog.DialogElements.InputDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.InputRule;
import com.aether.engine.ui.view.dialog.DialogElements.RefKind;
import com.aether.engine.ui.view.dialog.DialogElements.ServerActions;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable declarative Paper 26.3 Dialog YAML template compiling native {@code DialogBase} /
 * {@code DialogType} properties, unified base-plus-conditional-override {@code body}/{@code inputs}/
 * {@code buttons} rules, multi-layout views, variables, and lifecycle events.
 */
@ThreadSafe
public final class DialogTemplate implements ViewTemplate {


    public static final String MODE = "dialog";
    public static final RegistryKey<YamlCodec<? extends BodyDisplay>> BODY_CODEC_KEY =
            RegistryKey.of("aether:dialog_body_codec", codecType());
    public static final RegistryKey<YamlCodec<? extends InputDisplay>> INPUT_CODEC_KEY =
            RegistryKey.of("aether:dialog_input_codec", codecType());
    public static final String DEFAULT_TITLE = "Dialog";
    public static final long DEFAULT_CLICK_DELAY_MS = 150L;
    public static final long DEFAULT_LIFETIME_SECONDS = 300L;
    public static final int DEFAULT_COLUMNS = 2;
    public static final int DEFAULT_BUTTON_WIDTH = 150;
    public static final int DEFAULT_TEXT_WIDTH = 200;
    public static final int DEFAULT_ITEM_SIZE = 16;
    public static final int DEFAULT_TEXT_MAX_LENGTH = 32;
    public static final int DEFAULT_SOURCE_PER_PAGE = 10;

    /** Native MC 26.3 dialog layout kind. */
    public enum Kind { AUTO, NOTICE, CONFIRMATION, MULTI_ACTION, DIALOG_LIST, SERVER_LINKS }

    /** Client screen behavior executed after clicking a dialog action button. */
    public enum AfterAction { CLOSE, NONE, WAIT_FOR_RESPONSE }

    /** Non-native Aether framework options for dialog sessions. */
    public record Options(
            String permission,
            long minClickDelayMs,
            String defaultLayout,
            boolean backOnEsc,
            String primarySource,
            String fallbackMenu,
            long lifetimeSeconds,
            boolean seamless
    ) {
        public static final Options DEFAULT = new Options(
                "", DEFAULT_CLICK_DELAY_MS, "", false, "", "", DEFAULT_LIFETIME_SECONDS, true
        );

        public Options {
            permission = Objects.requireNonNull(permission, "permission").strip();
            if (minClickDelayMs < 0L) throw new IllegalArgumentException("minClickDelayMs must be >= 0: " + minClickDelayMs);
            defaultLayout = Objects.requireNonNull(defaultLayout, "defaultLayout").strip();
            primarySource = Objects.requireNonNull(primarySource, "primarySource").strip();
            fallbackMenu = Objects.requireNonNull(fallbackMenu, "fallbackMenu").strip();
            if (lifetimeSeconds < 1L) throw new IllegalArgumentException("lifetimeSeconds must be >= 1: " + lifetimeSeconds);
        }
    }

    /** Lifecycle open/close/cancel action programs. */
    public record Events(ActionProgram open, ActionProgram close, ActionProgram cancel) {
        public static final Events EMPTY = new Events(ActionProgram.EMPTY, ActionProgram.EMPTY, ActionProgram.EMPTY);

        public Events {
            Objects.requireNonNull(open, "open");
            Objects.requireNonNull(close, "close");
            Objects.requireNonNull(cancel, "cancel");
        }
    }

    /** Compiled single-layout dialog page. */
    public record Page(
            Kind resolvedKind,
            boolean canCloseWithEscape,
            boolean pause,
            AfterAction afterAction,
            int columns,
            int buttonWidth,
            List<BodyRule> bodies,
            List<InputRule> inputs,
            List<ButtonRule> buttons,
            @Nullable ButtonRule yes,
            @Nullable ButtonRule no,
            @Nullable ButtonRule action,
            @Nullable ButtonRule exitAction,
            List<DialogRef> dialogs
    ) {
        public Page {
            Objects.requireNonNull(resolvedKind, "resolvedKind");
            Objects.requireNonNull(afterAction, "afterAction");
            bodies = List.copyOf(Objects.requireNonNull(bodies, "bodies"));
            inputs = List.copyOf(Objects.requireNonNull(inputs, "inputs"));
            buttons = List.copyOf(Objects.requireNonNull(buttons, "buttons"));
            dialogs = List.copyOf(Objects.requireNonNull(dialogs, "dialogs"));
        }

        Map<String, ViewSourceStore.WindowSpec> activeSourceWindows() {
            Map<String, ViewSourceStore.WindowSpec> out = new LinkedHashMap<>();
            for (BodyRule b : bodies) {
                if (b.sourceId() != null) {
                    out.put(b.sourceId(), new ViewSourceStore.WindowSpec(b.perPage(), b.scrollStep()));
                }
                for (BodyBranch br : b.branches()) {
                    if (br.display() instanceof CustomBodyDisplay custom) {
                        custom.collectSourceWindows(w -> out.put(w.sourceId(), new ViewSourceStore.WindowSpec(w.perPage(), w.scrollStep())));
                    }
                }
            }
            for (InputRule in : inputs) {
                if (in.sourceId() != null) {
                    out.putIfAbsent(in.sourceId(), new ViewSourceStore.WindowSpec(Integer.MAX_VALUE, 1));
                }
            }
            for (ButtonRule btn : buttons) {
                if (btn.sourceId() != null) {
                    out.put(btn.sourceId(), new ViewSourceStore.WindowSpec(btn.perPage(), btn.scrollStep()));
                }
            }
            return out;
        }
    }

    private final String id;
    private final Options options;
    private final Map<String, CompiledRichText> titles;
    private final Map<String, CompiledRichText> externalTitles;
    private final Map<String, CompiledRichText> vars;
    private final Events events;
    private final String defaultLayoutId;
    private final Map<String, Page> layouts;
    private final Map<String, String> primarySourcesByLayout;
    private final Set<String> sourceIds;

    DialogTemplate(
            String id, Options options, Map<String, CompiledRichText> titles,
            Map<String, CompiledRichText> externalTitles, Map<String, CompiledRichText> vars,
            Events events, String defaultLayoutId, Map<String, Page> layouts
    ) {
        this.id = id;
        this.options = options;
        this.titles = titles;
        this.externalTitles = externalTitles;
        this.vars = vars;
        this.events = events;
        this.defaultLayoutId = defaultLayoutId;
        this.layouts = Collections.unmodifiableMap(layouts);
        this.sourceIds = collectSourceIds(this.layouts);
        this.primarySourcesByLayout = resolvePrimarySources(this.layouts, options.primarySource());
    }

    public static YamlCodec<DialogTemplate> codec() { return DialogTemplateParser.CODEC; }

    /** Decodes a dialog template from a mapping whose {@code mode} key was already validated by a dispatcher. */
    public static @Nullable DialogTemplate decodeTrustedMode(YamlNode.Mapping mapping, ConfigDiagnostics diagnostics) {
        return DialogTemplateParser.parseTrustedMode(
                Objects.requireNonNull(mapping, "mapping"), Objects.requireNonNull(diagnostics, "diagnostics")
        );
    }

    /** Attaches the live dialog body and input codec registries directly into {@code hub}. */
    public static void registerCodecsInto(RegistryHub hub) {
        Objects.requireNonNull(hub, "hub");
        hub.attach(BODY_CODEC_KEY, DialogElementsCodec.BODY_CODECS);
        hub.attach(INPUT_CODEC_KEY, DialogElementsCodec.INPUT_CODECS);
    }

    /** Registers an open {@link BodyDisplay} codec (such as {@code canvas}) into the shared body registry. */
    public static Registration registerBodyCodec(
            String id, YamlCodec<? extends BodyDisplay> codec, String owner, List<String> aliases
    ) {
        return DialogElementsCodec.registerBodyCodec(
                Objects.requireNonNull(id, "id"),
                Objects.requireNonNull(codec, "codec"),
                Objects.requireNonNull(owner, "owner"),
                Objects.requireNonNull(aliases, "aliases")
        );
    }

    public static DialogTemplate parse(YamlSection root) {
        return codec().decodeOrThrow(root);
    }

    public static @Nullable DialogTemplate parse(YamlSection root, ConfigDiagnostics diagnostics) {
        return DialogTemplateParser.parse(Objects.requireNonNull(root, "root"), Objects.requireNonNull(diagnostics, "diagnostics"));
    }

    @Override public String id() { return id; }
    @Override public String mode() { return MODE; }
    @Override public boolean isDialogOverlay() { return true; }
    @Override public String permission() { return options.permission(); }
    @Override public int layoutCount() { return layouts.size(); }
    @Override public boolean hasLayout(String layoutId) { return layouts.containsKey(layoutId); }
    @Override public String fallbackMenuId() { return options.fallbackMenu(); }
    public Options options() { return options; }
    @Override public Map<String, CompiledRichText> vars() { return vars; }
    public Events events() { return events; }
    @Override public String defaultLayoutId() { return defaultLayoutId; }
    public Page defaultPage() { return Objects.requireNonNull(layouts.get(defaultLayoutId)); }
    public @Nullable Page page(String layoutId) { return layouts.get(layoutId); }
    public Map<String, Page> layouts() { return layouts; }
    @Override public Set<String> sourceIds() { return sourceIds; }
    @Override public @Nullable String primarySourceFor(String layoutId) { return primarySourcesByLayout.get(layoutId); }

    public CompiledRichText titleFor(String layoutId) {
        return ViewParseSupport.resolveTitle(titles, layoutId, defaultLayoutId);
    }

    public @Nullable CompiledRichText externalTitleFor(String layoutId) {
        if (externalTitles.isEmpty()) return null;
        CompiledRichText exact = externalTitles.get(layoutId);
        return exact != null ? exact : externalTitles.get(WILDCARD_TITLE_KEY);
    }

    @Override
    public void collectOpenActions(List<UiAction.OpenView> out) {
        ViewTemplate.collectOpenActions(events.open(), out);
        ViewTemplate.collectOpenActions(events.close(), out);
        ViewTemplate.collectOpenActions(events.cancel(), out);
        for (Page page : layouts.values()) {
            for (BodyRule body : page.bodies()) collectFromBody(body, out);
            for (ButtonRule btn : page.buttons()) collectFromButton(btn, out);
            if (page.yes() != null) collectFromButton(page.yes(), out);
            if (page.no() != null) collectFromButton(page.no(), out);
            if (page.action() != null) collectFromButton(page.action(), out);
            if (page.exitAction() != null) collectFromButton(page.exitAction(), out);
        }
    }

    @Override
    public void validateCatalogRefs(String viewId, ViewCatalog catalog, List<String> warnings) {
        for (Page page : layouts.values()) {
            for (DialogRef ref : page.dialogs()) {
                if (ref.kind() != RefKind.DIALOG) continue;
                DialogTemplate target = catalog.templateAs(ref.id(), null, DialogTemplate.class);
                if (target == null) {
                    warnings.add("Dialog '" + viewId + "' references unknown dialog '" + ref.id() + "' in catalog '" + catalog.namespace() + "'");
                } else if (target.defaultPage().resolvedKind() == Kind.DIALOG_LIST) {
                    warnings.add("Dialog '" + viewId + "' nests dialog_list '" + ref.id() + "' which is unsupported inline");
                }
            }
        }
    }

    @Override
    public boolean openStatic(
            ViewCatalog.OpenRequest req, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable ViewNavHub navHub
    ) {
        return DialogView.from(req).scheduler(scheduler).placeholders(placeholders)
                .items(items).navHub(navHub).open(req.viewer()) != null;
    }

    private static void collectFromBody(BodyRule rule, List<UiAction.OpenView> out) {
        collectFromAction(rule.fallbackAction(), out);
        for (BodyBranch b : rule.branches()) {
            collectFromAction(b.action(), out);
            if (b.display() instanceof CustomBodyDisplay custom) {
                custom.collectActions(act -> collectFromAction(act, out));
            }
        }
    }

    private static void collectFromButton(ButtonRule rule, List<UiAction.OpenView> out) {
        collectFromAction(rule.fallbackAction(), out);
        for (ButtonBranch b : rule.branches()) {
            collectFromAction(b.action(), out);
        }
    }

    private static void collectFromAction(ButtonAction action, List<UiAction.OpenView> out) {
        if (action instanceof ServerActions sa) {
            ViewTemplate.collectOpenActions(sa.program(), out);
        }
    }

    private static Set<String> collectSourceIds(Map<String, Page> layouts) {
        Set<String> ids = new LinkedHashSet<>();
        for (Page page : layouts.values()) ids.addAll(page.activeSourceWindows().keySet());
        return Set.copyOf(ids);
    }

    private static Map<String, String> resolvePrimarySources(Map<String, Page> layouts, String explicit) {
        Map<String, String> out = new LinkedHashMap<>(layouts.size());
        for (var entry : layouts.entrySet()) {
            Set<String> keys = entry.getValue().activeSourceWindows().keySet();
            if (keys.isEmpty()) continue;
            String chosen = (!explicit.isEmpty() && keys.contains(explicit)) ? explicit : keys.iterator().next();
            out.put(entry.getKey(), chosen);
        }
        return Map.copyOf(out);
    }

    @SuppressWarnings("unchecked")
    private static <T> Class<YamlCodec<? extends T>> codecType() {
        return (Class<YamlCodec<? extends T>>) (Class<?>) YamlCodec.class;
    }
}
