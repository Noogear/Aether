package com.aether.sky.app.i18n;

import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.core.ViewTemplate;
import org.bukkit.plugin.Plugin;

import com.aether.core.config.YamlSync;

import java.nio.file.Path;

/** Compiles a shared layout with the labels supplied by its owning plugin. */
public record LocalizedViews(ViewTemplate chinese, ViewTemplate english) {
    public static Labels labels(Plugin owner) {
        return new Labels(resolver(owner, "zh_cn"), resolver(owner, "en_us"));
    }

    private static ConfigInterpolator resolver(Plugin owner, String locale) {
        var path = resource(owner, "lang/" + locale + "/views.yml", YamlSync.SyncMode.MERGE_MISSING);
        var labels = YamlLoader.loadFile(path);
        return ConfigInterpolator.of(k -> labels.string(k, null));
    }

    /** Compiles the owner's layouts with one pair of language catalogs. */
    public record Labels(ConfigInterpolator chinese, ConfigInterpolator english) {
        public LocalizedViews load(Plugin owner, String name) {
            var path = layout(owner, name);
            return new LocalizedViews(compile(path, chinese), compile(path, english));
        }
    }

    private static Path layout(Plugin owner, String name) {
        String file = "views/panels/" + name + ".yml";
        try (var panel = owner.getResource(file)) {
            if (panel == null) file = "views/dialogs/" + name + ".yml";
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
        return resource(owner, file, YamlSync.SyncMode.CREATE_ONLY);
    }

    private static Path resource(Plugin owner, String file, YamlSync.SyncMode mode) {
        Path path = owner.getDataPath().resolve(file);
        YamlSync.syncFile(path, () -> owner.getResource(file), mode, YamlSync.DEFAULT_MAX_BACKUPS);
        return path;
    }

    private static ViewTemplate compile(Path path, ConfigInterpolator resolver) {
        return ViewTemplates.parse(YamlLoader.loadFile(path.toString(), path, new YamlLoadOptions(resolver, true), null));
    }

    public ViewTemplate select(String locale) { return "en_us".equals(locale) ? english : chinese; }
}
