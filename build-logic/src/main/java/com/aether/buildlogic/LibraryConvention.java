package com.aether.buildlogic;

import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.plugins.JavaPluginExtension;

/**
 * Aether V3 library convention: Java 25 strict compilation, Javadoc validation, and sources JAR.
 */
public final class LibraryConvention implements Plugin<Project> {

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply("com.aether.java25");

        var java = project.getExtensions().getByType(JavaPluginExtension.class);
        java.withSourcesJar();

        project.getTasks().named("check").configure(check ->
                check.dependsOn(project.getTasks().named("javadoc")));
    }
}
