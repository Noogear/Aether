package com.aether.sky.app.island;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;

import java.util.Collections;
import java.util.Map;

/** Published template bindings share their immutable values. Only an edit copies the index arrays. */
public final class TemplateSet {
    static final TemplateSet EMPTY = new TemplateSet(Map.of());

    private final Object2ObjectOpenHashMap<String, PermissionTemplate> entries;
    private final Map<String, PermissionTemplate> view;

    public TemplateSet(Map<String, PermissionTemplate> templates) {
        this(new Object2ObjectOpenHashMap<>(templates));
    }

    private TemplateSet(Object2ObjectOpenHashMap<String, PermissionTemplate> entries) {
        this.entries = entries;
        this.view = Collections.unmodifiableMap(entries);
    }

    Map<String, PermissionTemplate> view() { return view; }

    TemplateSet with(String id, PermissionTemplate value) {
        if (value.equals(entries.get(id))) return this;
        var next = entries.clone();
        next.put(id, value);
        return new TemplateSet(next);
    }

    TemplateSet without(String id) {
        var next = entries.clone();
        next.remove(id);
        return new TemplateSet(next);
    }
}
