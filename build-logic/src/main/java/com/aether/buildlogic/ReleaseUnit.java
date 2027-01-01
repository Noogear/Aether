package com.aether.buildlogic;

import java.util.List;
import java.util.Objects;

/**
 * Deliverable-level release unit sharing one independent CalVer version and Git tag prefix.
 */
public record ReleaseUnit(String id, List<String> scopePaths) implements Comparable<ReleaseUnit> {

    public static final ReleaseUnit AETHER_LIB = new ReleaseUnit("aether-lib", List.of("lib"));

    public ReleaseUnit {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(scopePaths, "scopePaths");
        if (id.isBlank()) {
            throw new IllegalArgumentException("ReleaseUnit id must not be blank");
        }
        if (scopePaths.isEmpty()) {
            throw new IllegalArgumentException("ReleaseUnit scopePaths must not be empty");
        }
        scopePaths = List.copyOf(scopePaths);
    }

    /**
     * Maps any Gradle project path inside {@code Aether/} to its deliverable-level release unit.
     * All {@code :lib:*} modules share {@code aether-lib}; each {@code :plugins:<name>[:*]} plugin
     * forms an independent release unit scoped to {@code plugins/<name>}.
     */
    public static ReleaseUnit forProjectPath(String gradlePath) {
        if (gradlePath == null || gradlePath.isBlank() || ":".equals(gradlePath)) {
            return AETHER_LIB;
        }
        String trimmed = gradlePath.startsWith(":") ? gradlePath.substring(1) : gradlePath;
        String[] segments = trimmed.split(":");
        if (segments.length == 0 || "lib".equals(segments[0])) {
            return AETHER_LIB;
        }
        if ("plugins".equals(segments[0])) {
            if (segments.length >= 2 && !segments[1].isBlank()) {
                String pluginId = segments[1];
                return new ReleaseUnit(pluginId, List.of("plugins/" + pluginId));
            }
            return AETHER_LIB;
        }
        String top = segments[0];
        return new ReleaseUnit(top, List.of(top));
    }

    // 同名的 api、domain、app 若共用 group，Gradle 会将跨插件依赖当成版本冲突而静默择一。
    String moduleGroup(String rootGroup) {
        return equals(AETHER_LIB) ? rootGroup : rootGroup + "." + id;
    }

    @Override
    public int compareTo(ReleaseUnit other) {
        if (this.id.equals(AETHER_LIB.id) && !other.id.equals(AETHER_LIB.id)) {
            return -1;
        }
        if (!this.id.equals(AETHER_LIB.id) && other.id.equals(AETHER_LIB.id)) {
            return 1;
        }
        return this.id.compareTo(other.id);
    }
}
