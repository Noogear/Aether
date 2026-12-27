package com.aether.engine.ui.view;

import java.util.Set;
import com.aether.engine.ui.view.core.ViewCatalog;
import org.bukkit.plugin.Plugin;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.Reloadable;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.RegistryHub;
import com.aether.core.registry.RegistryKey;
import com.aether.engine.ui.view.canvas.CanvasBodyCodec;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Open declarative view facade registering built-in {@code container} (alias {@code menu}) and
 * {@code dialog} {@link ViewTemplate} codecs into a single live {@link AetherRegistry}.
 */
public final class ViewTemplates {

    public static final String DEFAULT_MODE = ContainerTemplate.MODE;
    public static final RegistryKey<YamlCodec<? extends ViewTemplate>> MODE_KEY =
            RegistryKey.of("aether:view_mode", codecType());

    private static final AetherRegistry<YamlCodec<? extends ViewTemplate>> REGISTRY = registerDefaults();
    private static final YamlCodec<ViewTemplate> CODEC = ViewTemplates::decode;

    private ViewTemplates() {}

    /** Compile and register one plugin's localized layouts as a single reloadable unit. */
    public static Reloadable registerLocalized(
            ViewCatalog catalog, Plugin owner, ResourceScope scope, ViewCatalog.ViewOpener opener, String... names
    ) {
        var views = new LocalizedViews(owner, Set.of(names));
        for (String name : names) {
            scope.own(catalog.register(name, viewer -> views.select(name, viewer), opener,
                    owner.getName(), AetherRegistry.DEFAULT_PRIORITY, List.of()));
        }
        return views;
    }

    /** Attaches the live view mode and dialog element codec registries directly into {@code hub}. */
    public static void registerInto(RegistryHub hub) {
        Objects.requireNonNull(hub, "hub");
        hub.attach(MODE_KEY, REGISTRY);
        DialogTemplate.registerCodecsInto(hub);
    }

    /** Dispatches any declarative YAML view document by its adaptive {@code mode} key (default {@code container}). */
    public static YamlCodec<ViewTemplate> codec() { return CODEC; }

    public static ViewTemplate parse(YamlSection root) {
        return CODEC.decodeOrThrow(root);
    }

    public static @Nullable ViewTemplate parse(YamlSection root, ConfigDiagnostics diagnostics) {
        return CODEC.decode(Objects.requireNonNull(root, "root"), Objects.requireNonNull(diagnostics, "diagnostics"));
    }

    private static AetherRegistry<YamlCodec<? extends ViewTemplate>> registerDefaults() {
        CanvasBodyCodec.register();
        AetherRegistry<YamlCodec<? extends ViewTemplate>> reg = new AetherRegistry<>(MODE_KEY);
        reg.register(ContainerTemplate.MODE, ContainerTemplate.codec(), "aether", AetherRegistry.DEFAULT_PRIORITY, List.of("menu"));
        reg.register(DialogTemplate.MODE, DialogTemplate.codec(), "aether", AetherRegistry.DEFAULT_PRIORITY, List.of());
        return reg;
    }

    private static @Nullable ViewTemplate decode(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping mapping)) {
            diag.error(node.span(), node.path(), "Expected YAML mapping for ViewTemplate");
            return null;
        }
        YamlNode modeNode = mapping.childAdaptive("mode");
        String rawMode = modeNode != null ? YamlCodec.STRING.decode(modeNode, diag) : DEFAULT_MODE;
        if (rawMode == null || rawMode.isBlank()) return null;
        YamlCodec<? extends ViewTemplate> target = YamlCodec.findAdaptive(REGISTRY, rawMode);
        if (target != null) {
            if (target == ContainerTemplate.codec()) return ContainerTemplate.decodeTrustedMode(mapping, diag);
            if (target == DialogTemplate.codec()) return DialogTemplate.decodeTrustedMode(mapping, diag);
            return target.decode(mapping, diag);
        }
        String hint = ConfigDiagnostics.closestMatch(rawMode, REGISTRY.primaryKeyPaths());
        diag.error(modeNode != null ? modeNode.span() : node.span(),
                modeNode != null ? modeNode.path() : mapping.fullPath("mode"),
                "Unknown view mode '" + rawMode + "'" + (hint != null ? ". Did you mean '" + hint + "'?" : ""));
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Class<YamlCodec<? extends ViewTemplate>> codecType() {
        return (Class<YamlCodec<? extends ViewTemplate>>) (Class<?>) YamlCodec.class;
    }
}
