package com.aether.engine.text;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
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
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Reloadable YAML message catalog built atop {@link ConfigHandle} and Paper 26.3's native Adventure 5.2
 * stack ({@link MiniMessage}, {@link TagResolver}, {@link Audience}, {@link Title}, and optional
 * {@link TranslationStore}/{@link GlobalTranslator} registration). Inherits non-destructive
 * {@link YamlSync.SyncMode#MERGE_MISSING} key sync and two-phase atomic reload from {@code aether-core}.
 */
public final class MessageCatalog implements Reloadable {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private record Snapshot(
            Map<String, String> templates,
            Map<String, Component> staticCache,
            TagResolver prefixResolver
    ) {}

    private static final class GlobalBinding {
        private final Key storeKey;
        private final String keyPrefix;
        private final Locale locale;
        private @Nullable TranslationStore<Component> activeStore;
        private boolean closed;

        GlobalBinding(Key storeKey, String keyPrefix, Locale locale) {
            this.storeKey = storeKey;
            this.keyPrefix = keyPrefix;
            this.locale = locale;
        }

        synchronized void publish(Snapshot snapshot) {
            if (closed) return;
            TranslationStore<Component> store = TranslationStore.component(storeKey);
            store.defaultLocale(locale);
            String prefix = keyPrefix.isEmpty() ? "" : keyPrefix + ".";
            for (var entry : snapshot.staticCache().entrySet()) {
                store.register(prefix + entry.getKey(), locale, entry.getValue());
            }
            TranslationStore<Component> prev = this.activeStore;
            if (prev != null) GlobalTranslator.translator().removeSource(prev);
            GlobalTranslator.translator().addSource(store);
            this.activeStore = store;
        }

        synchronized void uninstall() {
            closed = true;
            TranslationStore<Component> prev = this.activeStore;
            this.activeStore = null;
            if (prev != null) GlobalTranslator.translator().removeSource(prev);
        }
    }

    private final ConfigHandle<Snapshot> handle;
    private final AtomicReference<@Nullable GlobalBinding> globalBinding = new AtomicReference<>();

    public MessageCatalog(
            String name,
            Path file,
            @Nullable Supplier<@Nullable InputStream> defaultResource,
            String prefixKey
    ) {
        this(builder(name, file).defaultResource(defaultResource).prefixKey(prefixKey));
    }

    private MessageCatalog(Builder b) {
        String prefix = b.prefixKey;
        this.handle = ConfigHandle.<Snapshot>builder(b.name, b.file, (section, ignored) -> compileSnapshot(section, prefix))
                .defaultResource(b.defaultResource)
                .syncMode(b.syncMode)
                .interpolator(b.interpolator)
                .onSync(b.onSync)
                .onDiagnostics(b.onDiagnostics)
                .onCommit(this::syncGlobalBinding)
                .build();
    }

    public static MessageCatalog of(
            String name, Path file, @Nullable Supplier<@Nullable InputStream> defaultResource
    ) {
        return new MessageCatalog(name, file, defaultResource, "prefix");
    }

    public static Builder builder(String name, Path file) {
        return new Builder(name, file);
    }

    /**
     * Publishes pre-rendered static entries into Adventure 5.2's native {@link GlobalTranslator}
     * via {@link TranslationStore#component(Key)}, auto-unregistering when {@code scope} closes.
     */
    public ResourceScope.Registration registerGlobalTranslations(
            Key storeKey, String keyPrefix, Locale locale, ResourceScope scope
    ) {
        Objects.requireNonNull(storeKey, "storeKey");
        Objects.requireNonNull(keyPrefix, "keyPrefix");
        Objects.requireNonNull(locale, "locale");
        Objects.requireNonNull(scope, "scope");
        GlobalBinding binding = new GlobalBinding(storeKey, keyPrefix, locale);
        GlobalBinding previous = globalBinding.getAndSet(binding);
        if (previous != null) previous.uninstall();
        binding.publish(handle.get());
        return scope.register(() -> {
            globalBinding.compareAndSet(binding, null);
            binding.uninstall();
        });
    }

    /** O(1) pre-rendered static component lookup (zero MiniMessage parsing on hot paths). */
    public Component render(String key) {
        Component cached = handle.get().staticCache().get(key);
        return cached != null ? cached : Component.text(key);
    }

    /** Renders a dynamic template with native Adventure {@link TagResolver} arguments plus automatic {@code <prefix>}. */
    public Component render(String key, TagResolver... resolvers) {
        if (resolvers.length == 0) return render(key);
        Snapshot snap = handle.get();
        String template = snap.templates().get(key);
        if (template == null) return Component.text(key);
        TagResolver combined = TagResolver.builder()
                .resolver(snap.prefixResolver())
                .resolvers(resolvers)
                .build();
        return MINI.deserialize(template, combined);
    }

    public void send(Audience audience, String key) { audience.sendMessage(render(key)); }
    public void send(Audience audience, String key, TagResolver... resolvers) { audience.sendMessage(render(key, resolvers)); }
    public void sendActionBar(Audience audience, String key, TagResolver... resolvers) { audience.sendActionBar(render(key, resolvers)); }

    public void showTitle(
            Audience audience, String titleKey, @Nullable String subtitleKey,
            Title.@Nullable Times times, TagResolver... resolvers
    ) {
        Component title = render(titleKey, resolvers);
        Component subtitle = subtitleKey != null ? render(subtitleKey, resolvers) : Component.empty();
        audience.showTitle(times != null ? Title.title(title, subtitle, times) : Title.title(title, subtitle));
    }

    @Override public String reloadName() { return handle.reloadName(); }
    @Override public Prepared prepareReload() { return handle.prepareReload(); }

    private void syncGlobalBinding(Snapshot snapshot) {
        GlobalBinding binding = globalBinding.get();
        if (binding != null) binding.publish(snapshot);
    }

    private static Snapshot compileSnapshot(YamlSection section, String prefixKey) {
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

    public static final class Builder {
        private final String name;
        private final Path file;
        private @Nullable Supplier<@Nullable InputStream> defaultResource;
        private String prefixKey = "prefix";
        private YamlSync.SyncMode syncMode = YamlSync.SyncMode.MERGE_MISSING;
        private ConfigInterpolator interpolator = ConfigInterpolator.DISABLED;
        private @Nullable Consumer<YamlSync.SyncResult> onSync;
        private @Nullable Consumer<ConfigDiagnostics> onDiagnostics;

        private Builder(String name, Path file) {
            this.name = Objects.requireNonNull(name, "name");
            this.file = Objects.requireNonNull(file, "file");
        }

        public Builder defaultResource(@Nullable Supplier<@Nullable InputStream> defaultResource) { this.defaultResource = defaultResource; return this; }
        public Builder prefixKey(String prefixKey) { this.prefixKey = Objects.requireNonNull(prefixKey, "prefixKey"); return this; }
        public Builder syncMode(YamlSync.SyncMode syncMode) { this.syncMode = Objects.requireNonNull(syncMode, "syncMode"); return this; }
        public Builder interpolator(ConfigInterpolator interpolator) { this.interpolator = Objects.requireNonNull(interpolator, "interpolator"); return this; }
        public Builder onSync(@Nullable Consumer<YamlSync.SyncResult> onSync) { this.onSync = onSync; return this; }
        public Builder onDiagnostics(@Nullable Consumer<ConfigDiagnostics> onDiagnostics) { this.onDiagnostics = onDiagnostics; return this; }
        public MessageCatalog build() { return new MessageCatalog(this); }
    }
}
