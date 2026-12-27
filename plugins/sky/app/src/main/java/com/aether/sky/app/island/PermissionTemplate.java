package com.aether.sky.app.island;

import com.aether.sky.domain.TemplateHierarchy;
import com.aether.sky.domain.TriStateBitSet;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Editable template values, keyed by a stable island-local ID in IslandData. */
public record PermissionTemplate(String name, int priority, TriStateBitSet bits, Map<String, TriStateBitSet> worlds) {
    private static final Pattern WORLD_KEY = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final Pattern NAME = Pattern.compile("[\\p{L}0-9_-]{1,24}");

    public static final int MAX_COUNT = 128;
    public static final Set<String> SYSTEM = Set.of("owner", "visitor", "rule");
    public static final Set<String> PRESETS = Set.of("manager", "member", "coop");

    public static boolean validWorldKey(String key) {
        return WORLD_KEY.matcher(key).matches();
    }

    public static boolean validName(String name) {
        return NAME.matcher(name).matches();
    }

    public static boolean validId(String id) {
        return validName(id) && !SYSTEM.contains(id);
    }

    public static boolean reserved(String key) {
        return SYSTEM.contains(key) || PRESETS.contains(key);
    }

    public PermissionTemplate {
        if (!validId(name) || TemplateHierarchy.checkCustom(priority) != TemplateHierarchy.Violation.NONE) {
            throw new IllegalArgumentException("Invalid permission template: " + name);
        }
        worlds = Map.copyOf(worlds);
    }

    public static void validateAll(Map<String, PermissionTemplate> templates, Set<String> worlds) {
        if (!templates.keySet().containsAll(PRESETS)) throw new IllegalStateException("Missing built-in template");
        for (var entry : templates.entrySet()) {
            var template = entry.getValue();
            String id = entry.getKey();
            if (!id.equals(template.name()) && !validId(id)) throw new IllegalStateException("Invalid template ID: " + id);
            if (!worlds.containsAll(template.worlds().keySet())) throw new IllegalStateException("Missing template world");
        }
    }

    public TriStateBitSet world(String key) {
        return worlds.getOrDefault(key, TriStateBitSet.EMPTY);
    }

    public PermissionTemplate withWorld(String key, TriStateBitSet permissions) {
        var next = new HashMap<>(worlds);
        if (permissions.equals(TriStateBitSet.EMPTY)) next.remove(key);
        else next.put(key, permissions);
        return new PermissionTemplate(name, priority, bits, next);
    }
}
