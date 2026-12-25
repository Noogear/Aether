package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.RegistryHub;
import com.aether.core.registry.RegistryKey;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Open declarative view facade registering built-in {@code container} (alias {@code menu}) and
 * {@code dialog} {@link ViewTemplate} codecs into an {@link AetherRegistry} so future view
 * modes can be registered without modifying {@code ui.view.core}.
 */
public final class ViewTemplates {

    public static final String DEFAULT_MODE = ContainerTemplate.MODE;
    public static final RegistryKey<YamlCodec<? extends ViewTemplate>> MODE_KEY =
            RegistryKey.of("aether:view_mode", codecType());

    private static final AetherRegistry<YamlCodec<? extends ViewTemplate>> REGISTRY = registerDefaults();

    private static final YamlCodec<ViewTemplate> CODEC = ViewTemplates::decode;

    private ViewTemplates() {}

    /** Returns the live extensible {@link AetherRegistry} mapping view {@code mode} IDs to template codecs. */
    public static AetherRegistry<YamlCodec<? extends ViewTemplate>> registry() { return REGISTRY; }

    /** Registers built-in view mode and dialog element codecs into {@code hub}. */
    public static void registerInto(RegistryHub hub) {
        Objects.requireNonNull(hub, "hub");
        AetherRegistry<YamlCodec<? extends ViewTemplate>> views = hub.getOrCreate(MODE_KEY);
        views.register(ContainerTemplate.MODE, ContainerTemplate.codec(), "aether", AetherRegistry.DEFAULT_PRIORITY, List.of("menu"));
        views.register(DialogTemplate.MODE, DialogTemplate.codec(), "aether", AetherRegistry.DEFAULT_PRIORITY, List.of());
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
        AetherRegistry<YamlCodec<? extends ViewTemplate>> reg = AetherRegistry.create("view_mode");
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
        if (target != null) return target.decode(mapping, diag);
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
