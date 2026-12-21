package com.aether.buildlogic;

import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.VersionCatalogsExtension;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.testing.Test;
import org.gradle.jvm.toolchain.JavaLanguageVersion;

import java.util.List;

/**
 * Aether V3 Java 25 zero-warning compilation & JUnit 5 convention (BUILD-03).
 */
public final class Java25Convention implements Plugin<Project> {

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply("java-library");
        AetherRepositories.register(project);

        var java = project.getExtensions().getByType(JavaPluginExtension.class);
        java.getToolchain().getLanguageVersion().set(JavaLanguageVersion.of(25));

        project.getTasks().withType(JavaCompile.class).configureEach(task -> {
            var options = task.getOptions();
            options.getRelease().set(25);
            options.setEncoding("UTF-8");
            options.getCompilerArgs().addAll(List.of(
                    "-parameters",
                    "-Xlint:all,-serial,-processing,-try,-classfile",
                    "-Werror"
            ));
        });

        var libs = project.getRootProject()
                .getExtensions()
                .getByType(VersionCatalogsExtension.class)
                .named("libs");

        project.getDependencies().add("compileOnly", libs.findLibrary("jspecify").orElseThrow());
        project.getDependencies().add("compileOnly", libs.findLibrary("jetbrains-annotations").orElseThrow());
        project.getDependencies().add("testImplementation", libs.findLibrary("jspecify").orElseThrow());
        project.getDependencies().add("testImplementation", libs.findLibrary("jetbrains-annotations").orElseThrow());
        project.getDependencies().add("testImplementation", libs.findLibrary("junit-jupiter").orElseThrow());
        project.getDependencies().add("testRuntimeOnly", libs.findLibrary("junit-platform-launcher").orElseThrow());

        var sqliteTmp = project.getLayout().getBuildDirectory().dir("tmp/sqlite");
        project.getTasks().withType(Test.class).configureEach(test -> {
            test.useJUnitPlatform();
            var dir = sqliteTmp.get().getAsFile();
            test.doFirst(ignored -> {
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new IllegalStateException("Failed creating sqlite tmp dir: " + dir);
                }
            });
            test.systemProperty("org.sqlite.tmpdir", dir.getAbsolutePath());
        });
    }
}
