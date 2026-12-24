package com.aether.sky.app.i18n;

import com.aether.core.config.YamlSync;
import com.aether.core.kernel.ComponentContext;
import com.aether.engine.text.MessageCatalog;
import org.bukkit.plugin.Plugin;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Resolves configured plain text without interpreting player input as formatting. */
public final class SkyMessages {
    private static final Pattern ARG = Pattern.compile("\\{([0-9])}");
    private final Map<String, MessageCatalog> catalogs = new HashMap<>();

    public SkyMessages(Plugin plugin, ComponentContext context) {
        for (String locale : List.of("zh_cn", "en_us")) {
            for (String section : List.of("messages", "errors", "menus", "access", "addons", "permissions", "actions")) {
                String file = "lang/" + locale + "/" + section + ".yml";
                var catalog = MessageCatalog.builder("sky-" + locale + "-" + section, plugin.getDataPath().resolve(file))
                        .defaultResource(() -> plugin.getResource(file))
                        .syncMode(YamlSync.SyncMode.MERGE_MISSING).build();
                catalogs.put(locale + "/" + section, catalog);
                context.registerReloadable(catalog);
            }
        }
    }

    public String text(String locale, String key, Object... args) {
        int sep = key.indexOf('.');
        String section = sep < 0 ? "messages" : key.substring(0, sep);
        String path = key.substring(sep + 1);
        var catalog = catalogs.get(locale + "/" + section);
        if (catalog == null) throw new IllegalArgumentException(key);
        if (args.length > 0) args = translated(locale, key, args);
        return format(catalog.plain(path), args);
    }

    private Object[] translated(String locale, String key, Object[] args) {
        String section = switch (key) {
            case "errors.charge", "updated" -> "actions.";
            case "errors.denied", "permission" -> "permissions.";
            default -> "";
        };
        int index = key.equals("updated") ? 1 : 0;
        if (section.isEmpty() || index >= args.length) return args;
        Object[] copy = args.clone();
        copy[index] = text(locale, section + args[index].toString().replace(':', '-'));
        return copy;
    }

    static String format(String value, Object... args) {
        if (args.length == 0) return value;
        return ARG.matcher(value).replaceAll(m -> {
            int index = m.group(1).charAt(0) - '0';
            return index < args.length ? Matcher.quoteReplacement(String.valueOf(args[index])) : m.group();
        });
    }
}
