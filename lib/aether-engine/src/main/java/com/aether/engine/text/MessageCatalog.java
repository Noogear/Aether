package com.aether.engine.text;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.ResourceScope;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.translation.GlobalTranslator;
import net.kyori.adventure.translation.TranslationStore;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Reloadable YAML message catalog built atop {@link ConfigHandle} and {@link CompiledRichText}.
 * Pre-compiles every entry (baking {@code <prefix>}) once on load or two-phase reload for
 * zero-parse static rendering, injection-safe placeholder rendering,
 * frame-deduplicated multi-line list rendering, and native Adventure 5.2 {@link TranslationStore}.
 */
@ThreadSafe
public final class MessageCatalog implements Reloadable {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private record Snapshot(
            Map<String, CompiledRichText> templates,
            Map<String, List<CompiledRichText>> listTemplates,
            Map<String, List<Component>> staticListCache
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
            for (var entry : snapshot.templates().entrySet()) {
                store.register(prefix + entry.getKey(), locale, entry.getValue().staticComponent());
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

    public static Builder builder(String name, Path file) { return new Builder(name, file); }

    /** Publishes pre-rendered static entries into Adventure's {@link GlobalTranslator}, auto-unregistered on scope close. */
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
    @HotPath
    public Component render(String key) {
        CompiledRichText rich = handle.get().templates().get(key);
        return rich != null ? rich.staticComponent() : Component.text(key);
    }

    /** Renders a dynamic template with native Adventure {@link TagResolver} arguments plus pre-baked {@code <prefix>}. */
    @HotPath
    public Component render(String key, TagResolver... resolvers) {
        CompiledRichText rich = handle.get().templates().get(key);
        return rich != null ? rich.render(resolvers) : Component.text(key);
    }

    /** Renders a pre-compiled template resolving {@code %...%} via {@link CompiledRichText}. */
    @HotPath
    public Component render(
            String key,
            @Nullable PlaceholderService placeholders,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            TagResolver... resolvers
    ) {
        CompiledRichText rich = handle.get().templates().get(key);
        return rich != null ? rich.render(placeholders, primary, viewer, resolvers) : Component.text(key);
    }

    public void send(Audience audience, String key) { audience.sendMessage(render(key)); }
    public void send(Audience audience, String key, TagResolver... resolvers) { audience.sendMessage(render(key, resolvers)); }

    public void send(Player player, String key, PlaceholderService placeholders, TagResolver... resolvers) {
        player.sendMessage(render(key, placeholders, player, player, resolvers));
    }

    /** O(1) pre-rendered multi-line YAML list lookup (for item lore, help pages, and dialog bodies). */
    @HotPath
    public List<Component> renderList(String key) {
        List<Component> cached = handle.get().staticListCache().get(key);
        return cached != null ? cached : List.of();
    }

    /** Renders a multi-line YAML list with dynamic {@link TagResolver} arguments plus pre-baked {@code <prefix>}. */
    public List<Component> renderList(String key, TagResolver... resolvers) {
        if (resolvers.length == 0) return renderList(key);
        List<CompiledRichText> lines = handle.get().listTemplates().get(key);
        if (lines == null || lines.isEmpty()) return List.of();
        List<Component> out = new ArrayList<>(lines.size());
        for (int i = 0, n = lines.size(); i < n; i++) out.add(lines.get(i).render(resolvers));
        return List.copyOf(out);
    }

    /**
     * Renders a multi-line YAML list with {@link PlaceholderService} inside an automatic
     * {@link PlaceholderEvalScope} so repeated placeholders across lines execute at most once.
     */
    public List<Component> renderList(
            String key,
            @Nullable PlaceholderService placeholders,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            TagResolver... resolvers
    ) {
        if (placeholders == null) return renderList(key, resolvers);
        List<CompiledRichText> lines = handle.get().listTemplates().get(key);
        if (lines == null || lines.isEmpty()) return List.of();
        return PlaceholderEvalScope.call(() -> {
            List<Component> out = new ArrayList<>(lines.size());
            for (int i = 0, n = lines.size(); i < n; i++) {
                out.add(lines.get(i).render(placeholders, primary, viewer, resolvers));
            }
            return List.copyOf(out);
        });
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
        Map<String, CompiledRichText> compiled = new LinkedHashMap<>(flat.size());
        for (var entry : flat.entrySet()) {
            compiled.put(entry.getKey(), CompiledRichText.compile(entry.getValue(), MINI, prefixResolver));
        }
        Map<String, List<String>> flatLists = section.flattenStringLists();
        Map<String, List<CompiledRichText>> listTemplates = new LinkedHashMap<>(flatLists.size());
        Map<String, List<Component>> staticLists = new LinkedHashMap<>(flatLists.size());
        for (var entry : flatLists.entrySet()) {
            List<String> rawLines = entry.getValue();
            List<CompiledRichText> richLines = new ArrayList<>(rawLines.size());
            List<Component> staticLines = new ArrayList<>(rawLines.size());
            for (int i = 0, n = rawLines.size(); i < n; i++) {
                CompiledRichText rt = CompiledRichText.compile(rawLines.get(i), MINI, prefixResolver);
                richLines.add(rt);
                staticLines.add(rt.staticComponent());
            }
            listTemplates.put(entry.getKey(), List.copyOf(richLines));
            staticLists.put(entry.getKey(), List.copyOf(staticLines));
        }
        return new Snapshot(
                Collections.unmodifiableMap(compiled),
                Collections.unmodifiableMap(listTemplates),
                Collections.unmodifiableMap(staticLists)
        );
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
