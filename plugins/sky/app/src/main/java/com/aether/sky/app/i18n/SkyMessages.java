package com.aether.sky.app.i18n;

import com.aether.core.config.YamlSync;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.StageId;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.text.SafeMiniMessage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** Reloadable per-locale {@link MessageCatalog} bundle supporting dynamic locale discovery on reload. */
public final class SkyMessages implements Reloadable {
    private static final List<String> DEFAULT_LOCALES = List.of("zh_cn", "en_us");

    private final Plugin plugin;
    private final Supplier<String> defaultLocale;
    private volatile Map<String, MessageCatalog> catalogs;
    private volatile BiFunction<String, String, String> flagLabelResolver = (locale, key) -> key;

    public SkyMessages(Plugin plugin, ComponentContext context, Supplier<String> defaultLocale) {
        this.plugin = plugin;
        this.defaultLocale = defaultLocale;
        this.catalogs = buildCatalogs(discoverLocales(plugin));
        context.registerReloadable(this);
    }

    private Map<String, MessageCatalog> buildCatalogs(Set<String> discovered) {
        Map<String, MessageCatalog> map = new LinkedHashMap<>(discovered.size() * 2);
        for (String locale : discovered) map.put(locale, openCatalog(locale));
        return Collections.unmodifiableMap(map);
    }

    private MessageCatalog openCatalog(String locale) {
        String file = "lang/" + locale + "/messages.yml";
        return MessageCatalog.builder("sky-" + locale, plugin.getDataPath().resolve(file))
                .defaultResource(() -> plugin.getResource(file))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .build();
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

    @Override public String reloadName() { return "sky-messages"; }
    @Override public StageId stage() { return StageId.LOCALE; }
    @Override public Set<StageId> dependsOn() { return Set.of(StageId.CORE_CONFIG); }

    @Override
    public Prepared prepareReload() throws Exception {
        Map<String, MessageCatalog> prev = catalogs;
        Set<String> discovered = discoverLocales(plugin);
        Map<String, MessageCatalog> next = new LinkedHashMap<>(discovered.size() * 2);
        List<Prepared> prepared = new ArrayList<>(discovered.size());
        for (String locale : discovered) {
            MessageCatalog existing = prev.get(locale);
            if (existing != null) {
                prepared.add(existing.prepareReload());
                next.put(locale, existing);
            } else {
                next.put(locale, openCatalog(locale));
            }
        }
        Map<String, MessageCatalog> immutableNext = Collections.unmodifiableMap(next);
        return new Prepared() {
            @Override public void commit() throws Exception {
                for (Prepared p : prepared) p.commit();
                catalogs = immutableNext;
            }

            @Override public void rollback() {
                catalogs = prev;
                for (int i = prepared.size() - 1; i >= 0; i--) prepared.get(i).rollback();
            }

            @Override public void abort() {
                for (Prepared p : prepared) p.abort();
            }

            @Override public void afterCommit() {
                for (Prepared p : prepared) p.afterCommit();
            }
        };
    }

    public Set<String> locales() { return catalogs.keySet(); }

    /** Registers the unified permission label resolver {@code (locale, flagKey) -> displayLabel}. */
    public void flagLabelResolver(BiFunction<String, String, String> resolver) {
        flagLabelResolver = Objects.requireNonNull(resolver, "resolver");
    }

    public boolean hasKey(String locale, String key) {
        Map<String, MessageCatalog> map = catalogs;
        MessageCatalog catalog = map.get(effectiveLocale(map, locale));
        return catalog != null && catalog.contains(key);
    }

    private String effectiveLocale(Map<String, MessageCatalog> map, String locale) {
        if (map.containsKey(locale)) return locale;
        String def = defaultLocale.get();
        if (map.containsKey(def)) return def;
        return map.containsKey("zh_cn") ? "zh_cn" : map.keySet().iterator().next();
    }

    public Component rich(String locale, String key, Object... args) {
        Map<String, MessageCatalog> map = catalogs;
        String effective = effectiveLocale(map, locale);
        MessageCatalog catalog = Objects.requireNonNull(map.get(effective));
        if (args.length == 0) return catalog.render(key);
        Object[] resolved = translateArgs(effective, key, args);
        return catalog.render(key, toResolvers(resolved));
    }

    public String text(String locale, String key, Object... args) {
        Map<String, MessageCatalog> map = catalogs;
        String effective = effectiveLocale(map, locale);
        MessageCatalog catalog = Objects.requireNonNull(map.get(effective));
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
        copy[index] = prefix.equals("permissions.")
                ? flagLabelResolver.apply(locale, raw)
                : text(locale, prefix + raw.replace(':', '-'));
        return copy;
    }
}
