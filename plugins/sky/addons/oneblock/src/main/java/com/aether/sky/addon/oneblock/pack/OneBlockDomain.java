package com.aether.sky.addon.oneblock.pack;

import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/** Defines native kinds and their public names. Declaration order fixes the state allocation order. */
public enum OneBlockDomain {
    ASSET(true, "counter", "currency"),
    UPGRADE(true, "level", "recipe"),
    STATE(true, "per-block", "per-run", "gauge", "timed", "passive"),
    EVENT(true, "reserve", "once", "random", "guarantee"),
    CHALLENGE(true, "realm", "dungeon"),
    WORLD(false, "cycle", "overworld", "nether", "end"),
    SERVICE(false, Arrays.stream(OneBlockServices.Kind.values()).map(k -> k.name().toLowerCase(Locale.ROOT)).toArray(String[]::new)),
    BUTTON(false, "button");

    public final String name = name().toLowerCase(Locale.ROOT);
    public final String group = name + "s";
    private final boolean exposed;
    private final List<String> kinds;

    OneBlockDomain(boolean exposed, String... kinds) {
        this.exposed = exposed;
        this.kinds = List.of(kinds);
    }

    // 按能力名构建反向索引。命名冲突必须在注册时失败，不能覆盖另一种能力。
    private static final Map<String, OneBlockDomain> BY_KIND = Arrays.stream(values())
            .flatMap(domain -> domain.kinds.stream().map(kind -> Map.entry(kind, domain)))
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    public static final List<OneBlockDomain> SYMBOLS = Arrays.stream(values()).filter(d -> d.exposed).toList();

    public boolean stateful() { return exposed && this != ASSET; }

    public boolean accepts(String kind) { return BY_KIND.get(kind) == this; }

    static @Nullable OneBlockDomain ofKind(String kind) { return BY_KIND.get(kind); }

    public String key(String id) { return name + "." + id; }
}
