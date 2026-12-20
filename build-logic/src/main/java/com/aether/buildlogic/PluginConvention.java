package com.aether.buildlogic;

import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.file.DuplicatesStrategy;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.language.jvm.tasks.ProcessResources;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Aether V3 thin business-plugin packaging and Paper 26.3 / Folia / AetherLib contract guard (BUILD-02, BUILD-04).
 */
public final class PluginConvention implements Plugin<Project> {

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply("com.aether.java25");

        var ext = project.getExtensions().create("aetherPlugin", AetherPluginExtension.class);
        ext.getPluginName().convention(project.getName());
        ext.getBundleProjects().convention(List.of());
        ext.getPaperApiVersion().convention("26.3");
        ext.getRequireFoliaSupported().convention(true);
        ext.getRequireAetherLib().convention(true);

        var bundled = project.getConfigurations().create("aetherPluginContents", cfg -> {
            cfg.setCanBeConsumed(false);
            cfg.setTransitive(false);
        });

        project.afterEvaluate(p -> {
            for (String path : ext.getBundleProjects().get()) {
                p.getDependencies().add(bundled.getName(), p.getDependencies().project(Map.of("path", path)));
            }

            String pluginName = ext.getPluginName().get();
            String pluginVersion = p.getVersion().toString();
            String requiredApi = ext.getPaperApiVersion().get();
            boolean requireFolia = ext.getRequireFoliaSupported().get();
            boolean requireLib = ext.getRequireAetherLib().get();

            p.getTasks().named("processResources", ProcessResources.class, task -> {
                task.setFilteringCharset("UTF-8");
                task.getInputs().property("version", pluginVersion);
                task.getInputs().property("paperApiVersion", requiredApi);
                task.filesMatching("paper-plugin.yml", details -> details.expand(Map.of("version", pluginVersion)));
                task.doLast(ignored -> verifyDescriptor(task.getDestinationDir(), pluginName, requiredApi, requireFolia, requireLib));
            });

            p.getTasks().named("jar", Jar.class, jar -> {
                jar.getArchiveBaseName().set(pluginName);
                jar.setDuplicatesStrategy(DuplicatesStrategy.FAIL);
                jar.setPreserveFileTimestamps(false);
                jar.setReproducibleFileOrder(true);
                jar.from(bundled.getElements().map(files -> files.stream()
                        .map(f -> p.zipTree(f.getAsFile())).toList()));
                jar.exclude("META-INF/MANIFEST.MF");
            });

            if (requireLib) {
                var verifyDeps = p.getTasks().register("verifyRuntimeDependencies", task -> {
                    task.setGroup("verification");
                    task.setDescription("BUILD-02: Ensures AetherLib modules are declared compileOnly.");
                    task.doLast(ignored -> verifyCompileOnlyAetherLib(p, pluginName));
                });
                p.getTasks().named("check", check -> check.dependsOn(verifyDeps));
            }
        });
    }

    private static void verifyDescriptor(
            File destDir,
            String pluginName,
            String requiredApi,
            boolean requireFolia,
            boolean requireLib
    ) {
        File descFile = new File(destDir, "paper-plugin.yml");
        if (!descFile.isFile()) {
            throw new GradleException("Missing paper-plugin.yml in " + pluginName);
        }
        String descriptor;
        try {
            descriptor = Files.readString(descFile.toPath(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new GradleException("Failed reading paper-plugin.yml in " + pluginName, ex);
        }
        if (!Pattern.compile("(?m)^api-version:\\s*['\"]?" + Pattern.quote(requiredApi) + "['\"]?\\s*$")
                .matcher(descriptor).find()) {
            throw new GradleException("Invalid api-version (expected '" + requiredApi + "') in " + pluginName + "/paper-plugin.yml");
        }
        if (requireFolia && !Pattern.compile("(?m)^folia-supported:\\s*true\\s*$").matcher(descriptor).find()) {
            throw new GradleException("Missing 'folia-supported: true' in " + pluginName + "/paper-plugin.yml");
        }
        if (Pattern.compile("(?im)^\\s*(?:packetevents|sparrow)\\s*:").matcher(descriptor).find()) {
            throw new GradleException("BUILD-04: Forbidden legacy 'packetevents'/'sparrow' dependency in " + pluginName + "/paper-plugin.yml");
        }
        if (requireLib) {
            boolean hasLib = Pattern.compile("(?m)^\\s*AetherLib\\s*:").matcher(descriptor).find();
            boolean hasJoin = Pattern.compile("(?s)AetherLib\\s*:.*?join-classpath\\s*:\\s*true").matcher(descriptor).find();
            if (!hasLib || !hasJoin) {
                throw new GradleException("Missing AetherLib join-classpath: true in " + pluginName + "/paper-plugin.yml");
            }
        }
    }

    private static void verifyCompileOnlyAetherLib(Project project, String pluginName) {
        List<String> violations = new ArrayList<>();
        for (String cfgName : List.of("implementation", "api", "runtimeOnly")) {
            var cfg = project.getConfigurations().findByName(cfgName);
            if (cfg == null) continue;
            for (var dep : cfg.getDependencies()) {
                if (dep instanceof ExternalModuleDependency extDep
                        && "com.aether".equals(extDep.getGroup())
                        && extDep.getName().startsWith("aether-")) {
                    violations.add(cfgName + " -> " + extDep.getGroup() + ":" + extDep.getName());
                } else if (dep instanceof ProjectDependency projDep
                        && projDep.getPath().startsWith(":lib:aether-")) {
                    violations.add(cfgName + " -> " + projDep.getPath());
                }
            }
        }
        if (!violations.isEmpty()) {
            throw new GradleException(pluginName + " must declare AetherLib modules as compileOnly:\n  "
                    + String.join("\n  ", violations));
        }
    }
}
