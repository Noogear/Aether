package com.aether.sky.app.i18n;

import com.aether.core.config.YamlSync;
import com.aether.core.kernel.ComponentContext;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.SafeMiniMessage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Reloadable per-locale {@link MessageCatalog} wrapper backed by a single consolidated {@code messages.yml}. */
public final class SkyMessages {
    private static final List<String> DEFAULT_LOCALES = List.of("zh_cn", "en_us");
    private final Map<String, MessageCatalog> catalogs = new LinkedHashMap<>();
    private final Set<String> locales = new LinkedHashSet<>();
    private final Supplier<String> defaultLocale;

    public SkyMessages(Plugin plugin, ComponentContext context, Supplier<String> defaultLocale) {
        this.defaultLocale = defaultLocale;
        locales.addAll(discoverLocales(plugin));
        for (String locale : locales) {
            String file = "lang/" + locale + "/messages.yml";
            MessageCatalog catalog = MessageCatalog.builder("sky-" + locale, plugin.getDataPath().resolve(file))
                    .defaultResource(() -> plugin.getResource(file))
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                    .build();
            catalogs.put(locale, catalog);
            context.registerReloadable(catalog);
        }
    }

    static Set<String> discoverLocales(Plugin plugin) {
        Set<String> discovered = new LinkedHashSet<>(DEFAULT_LOCALES);
        Path langDir = plugin.getDataPath().resolve("lang");
        if (Files.isDirectory(langDir)) {
            try (var stream = Files.list(langDir)) {
                stream.filter(Files::isDirectory)
                        .map(p -> p.getFileName().toString().toLowerCase(Locale.ROOT))
                        .filter(name -> name.matches("[a-z]{2,3}_[a-z]{2,4}"))
                        .forEach(discovered::add);
            } catch (IOException ex) {
                plugin.getSLF4JLogger().warn("Failed to scan lang directory {}", langDir, ex);
            }
        }
        return discovered;
    }

    public Set<String> locales() {
        return Collections.unmodifiableSet(locales);
    }

    private String effectiveLocale(String locale) {
        if (catalogs.containsKey(locale)) return locale;
        String def = defaultLocale.get();
        if (catalogs.containsKey(def)) return def;
        return catalogs.containsKey("zh_cn") ? "zh_cn" : catalogs.keySet().iterator().next();
    }

    public Component rich(String locale, String key, Object... args) {
        String effective = effectiveLocale(locale);
        MessageCatalog catalog = catalogs.get(effective);
        if (catalog == null) return Component.text(key);
        if (args.length == 0) return catalog.render(key);
        Object[] resolved = translateArgs(effective, key, args);
        return catalog.render(key, toResolvers(resolved));
    }

    public String text(String locale, String key, Object... args) {
        String effective = effectiveLocale(locale);
        MessageCatalog catalog = catalogs.get(effective);
        if (catalog == null) return key;
        if (args.length == 0) return catalog.plain(key);
        return SafeMiniMessage.plainText(catalog.render(key, toResolvers(translateArgs(effective, key, args))));
    }

    private static TagResolver[] toResolvers(Object[] resolved) {
        TagResolver[] resolvers = new TagResolver[Math.min(resolved.length, 10)];
        for (int i = 0; i < resolvers.length; i++) {
            Object val = resolved[i];
            resolvers[i] = val instanceof Component comp
                    ? Placeholder.component("arg" + i, comp)
                    : Placeholder.unparsed("arg" + i, String.valueOf(val));
        }
        return resolvers;
    }

    private Object[] translateArgs(String locale, String key, Object[] args) {
        String prefix = switch (key) {
            case "errors.charge", "updated" -> "actions.";
            case "errors.denied", "permission" -> "permissions.";
            default -> "";
        };
        int index = key.equals("updated") ? 1 : 0;
        if (prefix.isEmpty() || index >= args.length) return args;
        Object[] copy = args.clone();
        String raw = String.valueOf(args[index]);
        copy[index] = prefix.equals("permissions.") && raw.equals("coop")
                ? text(locale, "access.manage-coop")
                : text(locale, prefix + raw.replace(':', '-'));
        return copy;
    }
}
