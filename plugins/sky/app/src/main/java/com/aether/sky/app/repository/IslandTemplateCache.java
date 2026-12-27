package com.aether.sky.app.repository;

import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.island.TemplateSet;
import com.aether.sky.app.storage.IslandTemplateCodec;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.util.function.Function;

/** Content-addressed source values contain no policy, island identity or mutable membership. */
final class IslandTemplateCache {
    private final Cache<ByteBuffer, TemplateSet> records = Caffeine.newBuilder()
            .maximumWeight(128 * 1024)
            .weigher((ByteBuffer key, TemplateSet value) -> 4096 + key.remaining())
            .build();
    private final @Nullable Cache<PermissionTemplate, PermissionTemplate> templates;

    IslandTemplateCache(boolean retainTemplates) {
        templates = retainTemplates ? Caffeine.newBuilder().maximumWeight(256 * 1024)
                .weigher((PermissionTemplate key, PermissionTemplate value) -> weight(value)).build() : null;
    }

    // The SQL row hands ownership of a fresh array to the cache. Compare all bytes, including the dictionary.
    TemplateSet decode(byte[] bytes) {
        return records.get(ByteBuffer.wrap(bytes), key -> {
            var decoded = IslandTemplateCodec.decode(key.array());
            if (templates != null) decoded.replaceAll((_, template) -> templates.get(template, Function.identity()));
            return new TemplateSet(decoded);
        });
    }

    private static int weight(PermissionTemplate value) {
        int weight = 256 + value.bits().encodedSize();
        for (var layer : value.worlds().values()) weight += 64 + layer.encodedSize();
        return weight;
    }
}
