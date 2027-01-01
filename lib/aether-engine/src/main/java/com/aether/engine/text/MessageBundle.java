package com.aether.engine.text;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.StageId;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.text.minimessage.translation.MiniMessageTranslationStore;
import net.kyori.adventure.translation.GlobalTranslator;
import net.kyori.adventure.translation.Translator;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** One stable Adventure source per plugin. A reload publishes all locales together. */
public final class MessageBundle implements Reloadable, Translator {
    public static final String FALLBACK = "zh_cn";
    private final Key name;
    private final String prefix;
    private final Path directory;
    private final Function<String, @Nullable InputStream> resource;
    private record Snapshot(MiniMessageTranslationStore store, Map<String, TranslatableComponent> keys, Set<Locale> languages) {}
    private volatile Snapshot snapshot;

    public MessageBundle(String id, Plugin plugin, ComponentContext context) {
        this(id, plugin.getDataPath(), plugin::getResource, context.scope());
        context.registerReloadable(this);
    }

    public MessageBundle(String id, Path directory, Function<String, @Nullable InputStream> resource, ResourceScope scope) {
        this.name = Key.key("aether", id);
        this.prefix = "aether." + id + ".";
        this.directory = directory;
        this.resource = resource;
        this.snapshot = load();
        GlobalTranslator.translator().addSource(this);
        scope.onClose(() -> GlobalTranslator.translator().removeSource(this));
    }

    public static Set<String> locales(Path directory) {
        var locales = new LinkedHashSet<String>();
        locales.add(FALLBACK);
        locales.add("en_us");
        Path lang = directory.resolve("lang");
        if (Files.isDirectory(lang)) {
            try (var paths = Files.list(lang)) {
                paths.filter(Files::isDirectory).map(path -> path.getFileName().toString())
                        .filter(id -> id.matches("[a-z]{2,3}_[a-z]{2,4}")).forEach(locales::add);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
        return locales;
    }

    private Snapshot load() {
        var keys = new HashMap<String, TranslatableComponent>();
        var languages = new LinkedHashSet<Locale>();
        var next = MiniMessageTranslationStore.create(name);
        next.defaultLocale(Locale.SIMPLIFIED_CHINESE);
        for (String id : locales(directory)) {
            String file = "lang/" + id + "/messages.yml";
            if (!Files.isRegularFile(directory.resolve(file)) && !id.equals(FALLBACK) && !id.equals("en_us")) continue;
            var messages = ConfigHandle.builder(name.value() + "-" + id, directory.resolve(file),
                            (section, ignored) -> section.flattenStrings())
                    .defaultResource(() -> resource.apply(file))
                    .syncMode(YamlSync.SyncMode.MERGE_MISSING).build().get();
            var locale = Objects.requireNonNull(Translator.parseLocale(id));
            languages.add(locale);
            String label = messages.getOrDefault("prefix", "");
            messages.forEach((key, value) -> {
                keys.computeIfAbsent(key, k -> Component.translatable(prefix + k));
                String template = value.replace("<prefix>", label);
                next.register(prefix + key, locale, template);
                if (id.equals("en_us")) next.register(prefix + key, Locale.ENGLISH, template);
                if (id.equals(FALLBACK)) next.register(prefix + key, Locale.CHINESE, template);
            });
        }
        return new Snapshot(next, Collections.unmodifiableMap(keys), Set.copyOf(languages));
    }

    @Override public Key name() { return name; }
    @Override public boolean canTranslate(String key, Locale locale) { return snapshot.store().canTranslate(key, locale); }
    @Override public @Nullable MessageFormat translate(String key, Locale locale) { return null; }
    @Override public @Nullable Component translate(TranslatableComponent message, Locale locale) {
        return snapshot.store().translate(message, locale);
    }

    @Override public String reloadName() { return name.value() + "-messages"; }
    @Override public StageId stage() { return StageId.LOCALE; }
    @Override public Set<StageId> dependsOn() { return Set.of(StageId.CORE_CONFIG); }

    @Override
    public Prepared prepareReload() {
        var previous = snapshot;
        var candidate = load();
        return new Prepared() {
            @Override public void commit() { snapshot = candidate; }
            @Override public void rollback() { snapshot = previous; }
        };
    }

    /** One selection policy for language directories and inline labels. */
    public static String locale(@Nullable Player viewer, Set<String> available) {
        String match = match(viewer, available);
        return available.contains(match) ? match : FALLBACK;
    }

    private static String match(@Nullable Player viewer, Set<String> available) {
        if (viewer == null) return FALLBACK;
        Locale locale = viewer.locale();
        String exact = locale.toString().toLowerCase(Locale.ROOT);
        if (available.contains(exact)) return exact;
        return switch (locale.getLanguage()) {
            case "en" -> "en_us";
            case "zh" -> FALLBACK;
            default -> exact;
        };
    }

    /** Inline names override packaged labels for the viewer's language. */
    public @Nullable String label(@Nullable Player viewer, Map<String, String> overrides, String key, @Nullable String missing) {
        if (!overrides.isEmpty()) {
            String id = match(viewer, overrides.keySet());
            String local = overrides.get(id);
            if (local != null && !local.isBlank()) return local;
        }
        var template = snapshot.keys().get(key);
        if (template != null) return plain(viewer, template);
        String fallback = overrides.get(FALLBACK);
        return fallback == null || fallback.isBlank() ? missing : fallback;
    }

    public static boolean hasTranslation(@Nullable Component component) {
        if (component == null) return false;
        if (component instanceof TranslatableComponent) return true;
        var children = component.children();
        for (int i = 0; i < children.size(); i++) {
            if (hasTranslation(children.get(i))) return true;
        }
        return false;
    }

    public boolean hasKey(String key) { return snapshot.keys().containsKey(key); }

    public Component render(String key) {
        var template = snapshot.keys().get(key);
        return template == null ? Component.text(key) : template;
    }

    public Component render(String key, Object... args) {
        var message = render(key);
        if (args.length == 0 || !(message instanceof TranslatableComponent template)) return message;
        ComponentLike[] values = new ComponentLike[args.length];
        for (int i = 0; i < args.length; i++) {
            values[i] = switch (args[i]) {
                case ComponentLike component -> component;
                case TagResolver tags -> Argument.tagResolver(tags);
                default -> Component.text(String.valueOf(args[i]));
            };
        }
        return Component.translatable(template.key(), values);
    }

    public void send(Audience target, String key, TagResolver... tags) {
        target.sendMessage(render(key, (Object[]) tags));
    }

    /** Pre-render immutable text for packet projections that cannot access live players. */
    public Map<Locale, String> translations(String key, Object... args) {
        var message = render(key, args);
        var values = new HashMap<Locale, String>();
        for (var locale : snapshot.languages()) {
            values.put(locale, SafeMiniMessage.plainText(GlobalTranslator.render(message, locale)));
        }
        return Map.copyOf(values);
    }

    public String text(@Nullable Player viewer, String key, Object... args) {
        return plain(viewer, render(key, args));
    }

    /** Render only at boundaries that cannot carry unresolved server translations. */
    public static Component localized(@Nullable Player viewer, Component message) {
        Locale locale = viewer == null ? Locale.SIMPLIFIED_CHINESE : viewer.locale();
        return GlobalTranslator.render(message, locale);
    }

    public static String plain(@Nullable Player viewer, Component message) {
        return SafeMiniMessage.plainText(localized(viewer, message));
    }
}
