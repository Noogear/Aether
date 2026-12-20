package com.aether.engine.text;

import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.kernel.Reloadable;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Reloadable YAML message catalog built directly on Paper 26.3's native Adventure stack
 * ({@link MiniMessage}, {@link TagResolver}, {@link Audience}, {@link Title}).
 * <p>
 * Pre-renders static templates into an immutable {@link Component} map at load/reload time for O(1)
 * zero-parse delivery, while dynamic placeholders delegate straight to native MiniMessage + Adventure.
 */
public final class MessageCatalog implements Reloadable {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private record Snapshot(
            Map<String, String> templates,
            Map<String, Component> staticCache,
            TagResolver prefixResolver
    ) {}

    private final String name;
    private final Path file;
    private final @Nullable Supplier<@Nullable InputStream> defaultResource;
    private final String prefixKey;
    private final AtomicReference<Snapshot> current;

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

    /** Plays a sound directly via Adventure 5.2's native {@link Sound} and {@link Audience#playSound(Sound)}. */
    public void playSound(Audience audience, Key soundKey, Sound.Source source, float volume, float pitch) {
        audience.playSound(Sound.sound(soundKey, source, volume, pitch));
    }

    @Override
    public String reloadName() {
        return name;
    }

    @Override
    public Prepared prepareReload() {
        Snapshot candidate = loadSnapshot();
        return () -> current.set(candidate);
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
}
