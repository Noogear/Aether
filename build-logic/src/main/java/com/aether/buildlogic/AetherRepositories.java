package com.aether.buildlogic;

import org.gradle.api.Project;

import java.util.List;

/**
 * Single centralized repository configuration shared across all Aether subprojects (BUILD-05).
 * Ensures modules applying {@code io.papermc.paperweight.userdev} (which registers project-level
 * repositories under {@code PREFER_PROJECT}) retain access to external hook repositories without
 * repeating {@code repositories {}} blocks in leaf build scripts.
 */
final class AetherRepositories {

    private static final List<String> MAVEN_URLS = List.of(
            "https://repo.papermc.io/repository/maven-public/",
            "https://repo.momirealms.net/releases/",
            "https://repo.extendedclip.com/releases/",
            "https://repo.bluecolored.de/releases/",
            "https://repo.codemc.org/repository/maven-public/",
            "https://jitpack.io"
    );

    private AetherRepositories() {}

    static void register(Project project) {
        var repos = project.getRepositories();
        repos.mavenCentral();
        for (String url : MAVEN_URLS) {
            repos.maven(repo -> repo.setUrl(url));
        }
    }
}
