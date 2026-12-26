package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.view.core.ViewTemplate;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** All layouts owned by one plugin are published in a single reload stage. */
final class LocalizedViews implements Reloadable {
    private final Plugin owner;
    private final Set<String> names;
    private volatile Map<String, Map<String, ViewTemplate>> templates;

    LocalizedViews(Plugin owner, Set<String> names) {
        this.owner = owner;
        this.names = names;
        this.templates = load();
    }

    ViewTemplate select(String name, @Nullable Player viewer) {
        var locales = templates.get(name);
        return locales.get(MessageBundle.locale(viewer, locales.keySet()));
    }

    @Override public String reloadName() { return "views-" + owner.getName(); }
    @Override public StageId stage() { return StageId.VIEWS; }
    @Override public Set<StageId> dependsOn() { return Set.of(StageId.LOCALE); }

    @Override
    public Prepared prepareReload() {
        var previous = templates;
        var next = load();
        return new Prepared() {
            @Override public void commit() { templates = next; }
            @Override public void rollback() { templates = previous; }
        };
    }

    private Map<String, Map<String, ViewTemplate>> load() {
        var labels = loadLabels(owner);
        var compiled = new LinkedHashMap<String, Map<String, ViewTemplate>>();
        for (String name : names) compiled.put(name, compileAll(owner, labels, name));
        return Map.copyOf(compiled);
    }

    private static Map<String, ConfigInterpolator> loadLabels(Plugin owner) {
        Set<String> locales = MessageBundle.locales(owner.getDataPath());
        Map<String, ConfigInterpolator> out = new LinkedHashMap<>();
        for (String locale : locales) {
            Path path = sync(owner, "lang/" + locale + "/views.yml");
            if (!Files.isRegularFile(path)) continue;
            YamlSection labels = YamlLoader.loadFile(path);
            out.put(locale, ConfigInterpolator.of(k -> labels.string(k, null)));
        }
        if (!out.containsKey(MessageBundle.FALLBACK)) throw new IllegalStateException("Missing default views for " + owner.getName());
        return Map.copyOf(out);
    }

    private static Map<String, ViewTemplate> compileAll(
            Plugin owner, Map<String, ConfigInterpolator> resolvers, String name
    ) {
        Path path = layout(owner, name);
        Map<String, ViewTemplate> out = new LinkedHashMap<>(resolvers.size());
        for (var entry : resolvers.entrySet()) {
            ConfigDiagnostics diag = new ConfigDiagnostics();
            YamlLoadOptions options = new YamlLoadOptions(entry.getValue(), true);
            YamlSection parsed = YamlLoader.loadFile(name, path, options, diag);
            diag.throwIfErrors(owner.getName() + ":" + name + ":" + entry.getKey());
            out.put(entry.getKey(), ViewTemplates.parse(parsed));
        }
        return Map.copyOf(out);
    }

    private static Path layout(Plugin owner, String name) {
        String file = "views/panels/" + name + ".yml";
        try (var panel = owner.getResource(file)) {
            if (panel == null) file = "views/dialogs/" + name + ".yml";
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return sync(owner, file);
    }

    private static Path sync(Plugin owner, String file) {
        Path path = owner.getDataPath().resolve(file);
        YamlSync.syncFile(path, () -> owner.getResource(file), YamlSync.SyncMode.MERGE_MISSING, YamlSync.DEFAULT_MAX_BACKUPS);
        return path;
    }
}
