package com.aether.sky.app.i18n;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.core.ViewTemplate;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Atomically reloads per-owner view labels and compiles all registered layouts across locales. */
public final class LocalizedViews {
    /** Single reloadable unit bundling one plugin's {@code views.yml} labels and all its compiled views. */
    public static final class OwnerBundle implements Reloadable {
        private final Plugin owner;
        private final Supplier<String> defaultLocale;
        private final Map<String, LocalizedViews> views = new ConcurrentHashMap<>();
        private final AtomicReference<Map<String, ConfigInterpolator>> resolvers;

        private OwnerBundle(Plugin owner, Supplier<String> defaultLocale) {
            this.owner = owner;
            this.defaultLocale = defaultLocale;
            this.resolvers = new AtomicReference<>(loadLabels(owner));
        }

        public LocalizedViews load(String name) {
            LocalizedViews created = new LocalizedViews(this, name);
            views.put(name, created);
            return created;
        }

        public void unload(String name) {
            views.remove(name);
        }

        public boolean isEmpty() {
            return views.isEmpty();
        }

        @Override public String reloadName() { return "views-" + owner.getName(); }
        @Override public StageId stage() { return StageId.VIEWS; }
        @Override public Set<StageId> dependsOn() { return Set.of(StageId.LOCALE); }

        @Override
        public Prepared prepareReload() {
            Map<String, ConfigInterpolator> nextResolvers = loadLabels(owner);
            Map<String, Map<String, ViewTemplate>> nextViews = new LinkedHashMap<>(views.size());
            for (var entry : views.entrySet()) {
                nextViews.put(entry.getKey(), compileAll(owner, nextResolvers, entry.getKey()));
            }
            var previous = resolvers.get();
            Map<LocalizedViews, Map<String, ViewTemplate>> old = new LinkedHashMap<>();
            return new Prepared() {
                @Override public void commit() {
                    resolvers.set(nextResolvers);
                    nextViews.forEach((name, templates) -> {
                        LocalizedViews target = views.get(name);
                        if (target != null) old.put(target, target.templates.getAndSet(templates));
                    });
                }
                @Override public void rollback() {
                    resolvers.set(previous);
                    old.forEach((target, templates) -> target.templates.set(templates));
                }
            };
        }
    }

    private final OwnerBundle bundle;
    private final AtomicReference<Map<String, ViewTemplate>> templates;

    private LocalizedViews(OwnerBundle bundle, String name) {
        this.bundle = bundle;
        this.templates = new AtomicReference<>(compileAll(bundle.owner, bundle.resolvers.get(), name));
    }

    public static OwnerBundle bundle(Plugin owner, Supplier<String> defaultLocale) {
        return new OwnerBundle(owner, defaultLocale);
    }

    public ViewTemplate defaultTemplate() {
        return select(bundle.defaultLocale.get());
    }

    public ViewTemplate select(String locale) {
        Map<String, ViewTemplate> map = templates.get();
        ViewTemplate found = map.get(locale);
        if (found != null) return found;
        ViewTemplate fallback = map.get(bundle.defaultLocale.get());
        if (fallback != null) return fallback;
        fallback = map.get("zh_cn");
        if (fallback != null) return fallback;
        return map.values().iterator().next();
    }

    private static Map<String, ConfigInterpolator> loadLabels(Plugin owner) {
        Set<String> locales = SkyMessages.discoverLocales(owner);
        Map<String, ConfigInterpolator> out = new LinkedHashMap<>();
        for (String locale : locales) {
            Path path = sync(owner, "lang/" + locale + "/views.yml", YamlSync.SyncMode.MERGE_MISSING);
            if (!Files.isRegularFile(path)) continue;
            YamlSection labels = YamlLoader.loadFile(path);
            out.put(locale, ConfigInterpolator.of(k -> labels.string(k, null)));
        }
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
        return sync(owner, file, YamlSync.SyncMode.MERGE_MISSING);
    }

    private static Path sync(Plugin owner, String file, YamlSync.SyncMode mode) {
        Path path = owner.getDataPath().resolve(file);
        YamlSync.syncFile(path, () -> owner.getResource(file), mode, YamlSync.DEFAULT_MAX_BACKUPS);
        return path;
    }
}
