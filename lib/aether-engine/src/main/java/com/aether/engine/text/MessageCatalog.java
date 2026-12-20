package com.aether.engine.text;

import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.ResourceScope;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import net.kyori.adventure.translation.GlobalTranslator;
import net.kyori.adventure.translation.TranslationStore;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Reloadable YAML message catalog built directly on Paper 26.3's native Adventure 5.2 stack
 * ({@link MiniMessage}, {@link TagResolver}, {@link Audience}, {@link Title}, and optional
 * {@link TranslationStore}/{@link GlobalTranslator} registration for client-locale rendering).
 */
public final class MessageCatalog implements Reloadable {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private record Snapshot(
            Map<String, String> templates,
            Map<String, Component> staticCache,
            TagResolver prefixResolver
    ) {}

    private record GlobalBinding(
            Key storeKey,
            String keyPrefix,
            Locale locale,
            AtomicReference<@Nullable TranslationStore<Component>> activeStore
    ) {}

    private final String name;
    private final Path file;
    private final @Nullable Supplier<@Nullable InputStream> defaultResource;
    private final String prefixKey;
    private final AtomicReference<Snapshot> current;
    private final AtomicReference<@Nullable GlobalBinding> globalBinding = new AtomicReference<>();

    public MessageCatalog(
            String name,
            Path file,
            @Nullable Supplier<@Nullable InputStream> defaultResource,
            String prefixKey
    ) {
        this.name = Objects.requireNonNull(name, "name");
        this.file = Objects.requireNonNull(file, "file");
        this.defaultResource = defaultResource;
        this.prefixKey = Objects.requireNonNull(prefixKey, "prefixKey");
        this.current = new AtomicReference<>(loadSnapshot());
    }

    public static MessageCatalog of(
            String name,
            Path file,
            @Nullable Supplier<@Nullable InputStream> defaultResource
    ) {
        return new MessageCatalog(name, file, defaultResource, "prefix");
    }

    /**
     * Publishes this catalog's pre-rendered static entries into Adventure 5.2's native {@link GlobalTranslator}
     * via {@link TranslationStore#component(Key)}, enabling {@link Component#translatable(String)} rendering
     * across chat, item lore, native menu titles, and Paper Dialogs.
     */
    public ResourceScope.Registration registerGlobalTranslations(
            Key storeKey,
            String keyPrefix,
            Locale locale,
            ResourceScope scope
    ) {
        Objects.requireNonNull(storeKey, "storeKey");
        Objects.requireNonNull(keyPrefix, "keyPrefix");
        Objects.requireNonNull(locale, "locale");
        Objects.requireNonNull(scope, "scope");

        GlobalBinding binding = new GlobalBinding(storeKey, keyPrefix, locale, new AtomicReference<>());
        GlobalBinding previous = globalBinding.getAndSet(binding);
        if (previous != null) {
            uninstallStore(previous);
        }
        publishStore(binding, current.get());
        return scope.register(() -> {
            globalBinding.compareAndSet(binding, null);
            uninstallStore(binding);
        });
    }

    /** O(1) pre-rendered static component lookup (zero MiniMessage parsing on hot paths). */
    public Component render(String key) {
        Snapshot snap = current.get();
        Component cached = snap.staticCache().get(key);
        return cached != null ? cached : Component.text(key);
    }

    /** Renders a dynamic template with native Adventure {@link TagResolver} arguments plus automatic {@code <prefix>}. */
    public Component render(String key, TagResolver... resolvers) {
        if (resolvers.length == 0) {
            return render(key);
        }
        Snapshot snap = current.get();
        String template = snap.templates().get(key);
        if (template == null) {
            return Component.text(key);
        }
        TagResolver combined = TagResolver.builder()
                .resolver(snap.prefixResolver())
                .resolvers(resolvers)
                .build();
        return MINI.deserialize(template, combined);
    }

    public void send(Audience audience, String key) {
        audience.sendMessage(render(key));
    }

    public void send(Audience audience, String key, TagResolver... resolvers) {
        audience.sendMessage(render(key, resolvers));
    }

    public void sendActionBar(Audience audience, String key, TagResolver... resolvers) {
        audience.sendActionBar(render(key, resolvers));
    }

    public void showTitle(
            Audience audience,
            String titleKey,
            @Nullable String subtitleKey,
            Title.@Nullable Times times,
            TagResolver... resolvers
    ) {
        Component title = render(titleKey, resolvers);
        Component subtitle = subtitleKey != null ? render(subtitleKey, resolvers) : Component.empty();
        Title nativeTitle = times != null ? Title.title(title, subtitle, times) : Title.title(title, subtitle);
        audience.showTitle(nativeTitle);
    }

    @Override
    public String reloadName() {
        return name;
    }

    @Override
    public Prepared prepareReload() {
        Snapshot candidate = loadSnapshot();
        return () -> {
            current.set(candidate);
            GlobalBinding binding = globalBinding.get();
            if (binding != null) {
                publishStore(binding, candidate);
            }
        };
    }

    private Snapshot loadSnapshot() {
        YamlSection section = YamlLoader.loadOrCreate(file, defaultResource);
        Map<String, String> flat = section.flattenStrings();
        String rawPrefix = flat.getOrDefault(prefixKey, "");
        Component prefixComponent = rawPrefix.isEmpty() ? Component.empty() : MINI.deserialize(rawPrefix);
        TagResolver prefixResolver = Placeholder.component("prefix", prefixComponent);

        Map<String, Component> staticCache = new LinkedHashMap<>(flat.size());
        for (var entry : flat.entrySet()) {
            staticCache.put(entry.getKey(), MINI.deserialize(entry.getValue(), prefixResolver));
        }
        return new Snapshot(flat, Collections.unmodifiableMap(staticCache), prefixResolver);
    }

    private static void publishStore(GlobalBinding binding, Snapshot snapshot) {
        TranslationStore<Component> store = TranslationStore.component(binding.storeKey());
        store.defaultLocale(binding.locale());
        String prefix = binding.keyPrefix().isEmpty() ? "" : binding.keyPrefix() + ".";
        for (var entry : snapshot.staticCache().entrySet()) {
            store.register(prefix + entry.getKey(), binding.locale(), entry.getValue());
        }
        TranslationStore<Component> prev = binding.activeStore().getAndSet(store);
        if (prev != null) {
            GlobalTranslator.translator().removeSource(prev);
        }
        GlobalTranslator.translator().addSource(store);
    }

    private static void uninstallStore(GlobalBinding binding) {
        TranslationStore<Component> prev = binding.activeStore().getAndSet(null);
        if (prev != null) {
            GlobalTranslator.translator().removeSource(prev);
        }
    }
}
