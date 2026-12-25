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
import com.aether.core.kernel.StageId;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.translation.GlobalTranslator;
import net.kyori.adventure.translation.TranslationStore;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Reloadable YAML message catalog built atop {@link ConfigHandle} and {@link CompiledRichText}.
 * Pre-compiles every entry (baking {@code <prefix>}) once on load or two-phase reload for
 * cached static rendering, injection-safe placeholder rendering,
 * frame-deduplicated multi-line list rendering, and native Adventure 5.2 {@link TranslationStore}.
 */
@ThreadSafe
public final class MessageCatalog implements Reloadable {

    private static final Logger LOG = LoggerFactory.getLogger(MessageCatalog.class);
    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private record Snapshot(
            Map<String, CompiledRichText> templates,
            Map<String, List<CompiledRichText>> listTemplates,
            Map<String, List<Component>> staticListCache, Map<String, String> plain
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
            for (var entry : snapshot.staticListCache().entrySet()) {
                store.register(prefix + entry.getKey(), locale, Component.join(JoinConfiguration.newlines(), entry.getValue()));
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
    private final Set<String> warnedMissingKeys = ConcurrentHashMap.newKeySet();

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

    /** Returns a precompiled single-line message without formatting, or its key when absent. */
    public String plain(String key) {
        String value = handle.get().plain().get(key);
        if (value != null) return value;
        warnMissing(key);
        return key;
    }

    /** O(1) pre-rendered static component lookup (zero MiniMessage parsing on hot paths). */
    @HotPath
    public Component render(String key) {
        return renderStatic(handle.get(), key);
    }

    /** Renders a dynamic template with native Adventure {@link TagResolver} arguments plus pre-baked {@code <prefix>}. */
    @HotPath
    public Component render(String key, TagResolver... resolvers) {
        if (resolvers.length == 0) return render(key);
        Snapshot snap = handle.get();
        CompiledRichText rich = snap.templates().get(key);
        if (rich != null) return rich.render(resolvers);
        List<CompiledRichText> lines = snap.listTemplates().get(key);
        if (lines == null) {
            warnMissing(key);
            return Component.text(key);
        }
        return joinRenderedLines(lines, resolvers);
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
        Snapshot snap = handle.get();
        CompiledRichText rich = snap.templates().get(key);
        if (rich != null) return rich.render(placeholders, primary, viewer, resolvers);
        List<CompiledRichText> lines = snap.listTemplates().get(key);
        if (lines == null) {
            warnMissing(key);
            return Component.text(key);
        }
        if (placeholders == null) return resolvers.length == 0 ? renderStatic(snap, key) : joinRenderedLines(lines, resolvers);
        List<Component> rendered = CompiledRichText.renderLines(lines, placeholders, primary, viewer, null, resolvers);
        return Component.join(JoinConfiguration.newlines(), rendered);
    }

    private Component renderStatic(Snapshot snap, String key) {
        CompiledRichText rich = snap.templates().get(key);
        if (rich != null) return rich.staticComponent();
        List<Component> list = snap.staticListCache().get(key);
        if (list != null) return Component.join(JoinConfiguration.newlines(), list);
        warnMissing(key);
        return Component.text(key);
    }

    private void warnMissing(String key) {
        if (warnedMissingKeys.add(key)) {
            LOG.warn("Missing message key '{}' in catalog '{}'", key, handle.reloadName());
        }
    }

    private static Component joinRenderedLines(List<CompiledRichText> lines, TagResolver... resolvers) {
        if (lines.isEmpty()) return Component.empty();
        List<Component> out = new ArrayList<>(lines.size());
        for (int i = 0, n = lines.size(); i < n; i++) out.add(lines.get(i).render(resolvers));
        return Component.join(JoinConfiguration.newlines(), out);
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
        if (cached != null) return cached;
        warnMissing(key);
        return List.of();
    }

    /** Renders a multi-line YAML list with dynamic {@link TagResolver} arguments plus pre-baked {@code <prefix>}. */
    public List<Component> renderList(String key, TagResolver... resolvers) {
        if (resolvers.length == 0) return renderList(key);
        List<CompiledRichText> lines = handle.get().listTemplates().get(key);
        if (lines == null) {
            warnMissing(key);
            return List.of();
        }
        if (lines.isEmpty()) return List.of();
        List<Component> out = new ArrayList<>(lines.size());
        for (int i = 0, n = lines.size(); i < n; i++) out.add(lines.get(i).render(resolvers));
        return List.copyOf(out);
    }

    /** Renders a multi-line YAML list with structured {@link TextParams} and {@link TagResolver}s. */
    public List<Component> renderList(String key, @Nullable TextParams params, TagResolver... resolvers) {
        return renderList(key, null, null, null, params, resolvers);
    }

    /**
     * Renders a multi-line YAML list with {@link PlaceholderService} via {@link CompiledRichText#renderLines}
     * inside an automatic {@link PlaceholderEvalScope}.
     */
    public List<Component> renderList(
            String key,
            @Nullable PlaceholderService placeholders,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            TagResolver... resolvers
    ) {
        return renderList(key, placeholders, primary, viewer, null, resolvers);
    }

    /** Renders a multi-line YAML list with {@link PlaceholderService} and structured {@link TextParams}. */
    public List<Component> renderList(
            String key,
            @Nullable PlaceholderService placeholders,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            @Nullable TextParams params,
            TagResolver... resolvers
    ) {
        if (placeholders == null && params == null) return renderList(key, resolvers);
        List<CompiledRichText> lines = handle.get().listTemplates().get(key);
        if (lines == null) {
            warnMissing(key);
            return List.of();
        }
        return CompiledRichText.renderLines(lines, placeholders, primary, viewer, params, resolvers);
    }

    @Override public String reloadName() { return handle.reloadName(); }
    @Override public StageId stage() { return StageId.LOCALE; }
    @Override public Set<StageId> dependsOn() { return Set.of(StageId.CORE_CONFIG); }
    @Override public Prepared prepareReload() { return handle.prepareReload(); }

    private void syncGlobalBinding(Snapshot snapshot) {
        GlobalBinding binding = globalBinding.get();
        if (binding != null) binding.publish(snapshot);
    }

    private static Snapshot compileSnapshot(YamlSection section, String prefixKey) {
        Map<String, List<String>> flatLists = section.flattenStringLists();
        Map<String, String> flat = section.flattenStrings();
        String rawPrefix = flat.getOrDefault(prefixKey, "");
        Component prefixComponent = rawPrefix.isEmpty() ? Component.empty() : MINI.deserialize(rawPrefix);
        TagResolver prefixResolver = Placeholder.component("prefix", prefixComponent);
        Map<String, CompiledRichText> compiled = new LinkedHashMap<>(Math.max(1, flat.size() - flatLists.size()));
        for (var entry : flat.entrySet()) {
            if (flatLists.containsKey(entry.getKey())) continue;
            compiled.put(entry.getKey(), CompiledRichText.compile(entry.getValue(), MINI, prefixResolver));
        }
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
        var plain = new LinkedHashMap<String, String>();
        compiled.forEach((key, rich) -> plain.put(key, SafeMiniMessage.plainText(rich.staticComponent())));
        return new Snapshot(
                Collections.unmodifiableMap(compiled),
                Collections.unmodifiableMap(listTemplates),
                Collections.unmodifiableMap(staticLists), Map.copyOf(plain)
        );
    }

    /** Fluent builder for configuring and loading a {@link MessageCatalog}. */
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
