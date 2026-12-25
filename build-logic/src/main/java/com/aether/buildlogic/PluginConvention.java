package com.aether.buildlogic;

import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.DuplicatesStrategy;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.language.jvm.tasks.ProcessResources;

import javax.inject.Inject;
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

    private static final Pattern DEPENDENCIES_HEADER = Pattern.compile("^(\\s*)dependencies\\s*:\\s*$");
    private static final Pattern SERVER_HEADER = Pattern.compile("^(\\s*)server\\s*:\\s*$");
    private static final Pattern AETHER_LIB_HEADER = Pattern.compile("^(\\s*)AetherLib\\s*:(.*)$");
    private static final Pattern INLINE_JOIN_TRUE = Pattern.compile("\\bjoin-classpath\\s*:\\s*true\\b");
    private static final Pattern FORBIDDEN_LEGACY_DEP = Pattern.compile("(?im)^\\s*(?:packetevents|sparrow)\\s*:");

    private final ArchiveOperations archives;

    @Inject
    public PluginConvention(ArchiveOperations archives) {
        this.archives = archives;
    }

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
            cfg.defaultDependencies(deps -> {
                for (String path : ext.getBundleProjects().get()) {
                    deps.add(project.getDependencies().project(Map.of("path", path)));
                }
            });
        });

        Provider<String> pluginVersion = project.provider(() -> project.getVersion().toString());
        configureProcessResources(project, ext, pluginVersion);
        configureJar(project, ext, bundled);
        configureRuntimeDependencyGuard(project, ext);
    }

    private void configureProcessResources(Project project, AetherPluginExtension ext, Provider<String> pluginVersion) {
        var pluginName = ext.getPluginName();
        var requiredApi = ext.getPaperApiVersion();
        var requireFolia = ext.getRequireFoliaSupported();
        var requireLib = ext.getRequireAetherLib();
        project.getTasks().named("processResources", ProcessResources.class, task -> {
            task.setFilteringCharset("UTF-8");
            task.getInputs().property("version", pluginVersion);
            task.getInputs().property("pluginName", pluginName);
            task.getInputs().property("paperApiVersion", requiredApi);
            task.getInputs().property("requireFoliaSupported", requireFolia);
            task.getInputs().property("requireAetherLib", requireLib);
            task.filesMatching("paper-plugin.yml", details -> details.expand(Map.of("version", pluginVersion.get())));
            task.doLast(ignored -> verifyDescriptor(
                    task.getDestinationDir(), pluginName.get(), requiredApi.get(), requireFolia.get(), requireLib.get()
            ));
        });
    }

    private void configureJar(Project project, AetherPluginExtension ext, org.gradle.api.artifacts.Configuration bundled) {
        ArchiveOperations ops = this.archives;
        project.getTasks().named("jar", Jar.class, jar -> {
            jar.getArchiveBaseName().set(ext.getPluginName());
            jar.setDuplicatesStrategy(DuplicatesStrategy.FAIL);
            jar.setPreserveFileTimestamps(false);
            jar.setReproducibleFileOrder(true);
            jar.from(bundled.getElements().map(files -> files.stream()
                    .map(f -> ops.zipTree(f.getAsFile())).toList()));
            jar.exclude("META-INF/MANIFEST.MF");
        });
    }

    private static void configureRuntimeDependencyGuard(Project project, AetherPluginExtension ext) {
        Provider<List<String>> violations = project.provider(() -> collectCompileOnlyViolations(project));
        var pluginName = ext.getPluginName();
        var requireLib = ext.getRequireAetherLib();
        var verifyDeps = project.getTasks().register("verifyRuntimeDependencies", task -> {
            task.setGroup("verification");
            task.setDescription("BUILD-02: Ensures AetherLib modules are declared compileOnly.");
            task.onlyIf(ignored -> requireLib.get());
            task.getInputs().property("violations", violations);
            task.doLast(ignored -> {
                List<String> found = violations.get();
                if (!found.isEmpty()) {
                    throw new GradleException(pluginName.get() + " must declare AetherLib modules as compileOnly:\n  "
                            + String.join("\n  ", found));
                }
            });
        });
        project.getTasks().named("check", check -> check.dependsOn(verifyDeps));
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
        String uncommented = stripAllComments(descriptor);
        if (!Pattern.compile("(?m)^version:\\s*['\"]?[^'\"\\s]+['\"]?\\s*$").matcher(uncommented).find()
                || uncommented.contains("${version}")) {
            throw new GradleException("Missing or unexpanded 'version' in " + pluginName + "/paper-plugin.yml");
        }
        if (!Pattern.compile("(?m)^api-version:\\s*['\"]?" + Pattern.quote(requiredApi) + "['\"]?\\s*$")
                .matcher(uncommented).find()) {
            throw new GradleException("Invalid api-version (expected '" + requiredApi + "') in " + pluginName + "/paper-plugin.yml");
        }
        if (requireFolia && !Pattern.compile("(?m)^folia-supported:\\s*true\\s*$").matcher(uncommented).find()) {
            throw new GradleException("Missing 'folia-supported: true' in " + pluginName + "/paper-plugin.yml");
        }
        if (FORBIDDEN_LEGACY_DEP.matcher(uncommented).find()) {
            throw new GradleException("BUILD-04: Forbidden legacy 'packetevents'/'sparrow' dependency in " + pluginName + "/paper-plugin.yml");
        }
        if (requireLib && !hasAetherLibJoinClasspath(descriptor)) {
            throw new GradleException("Missing AetherLib join-classpath: true in " + pluginName + "/paper-plugin.yml");
        }
    }

    static boolean hasAetherLibJoinClasspath(String descriptor) {
        String[] lines = descriptor.split("\\R");
        int depsIndent = -1;
        int serverIndent = -1;
        for (int i = 0; i < lines.length; i++) {
            String clean = stripComment(lines[i]);
            if (clean.isBlank()) continue;
            int indent = leadingSpaces(clean);
            if (depsIndent >= 0 && indent <= depsIndent) {
                depsIndent = -1;
                serverIndent = -1;
            }
            if (serverIndent >= 0 && indent <= serverIndent) {
                serverIndent = -1;
            }
            if (depsIndent < 0) {
                var depsMatch = DEPENDENCIES_HEADER.matcher(clean);
                if (depsMatch.matches()) depsIndent = depsMatch.group(1).length();
                continue;
            }
            if (serverIndent < 0) {
                var serverMatch = SERVER_HEADER.matcher(clean);
                if (serverMatch.matches() && serverMatch.group(1).length() > depsIndent) {
                    serverIndent = serverMatch.group(1).length();
                }
                continue;
            }
            var match = AETHER_LIB_HEADER.matcher(clean);
            if (!match.matches() || match.group(1).length() <= serverIndent) continue;
            if (matchesAetherLibEntry(lines, i, match.group(2).trim(), match.group(1).length())) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAetherLibEntry(
            String[] lines, int headerIndex, String rest, int baseIndent
    ) {
        if (rest.startsWith("{")) {
            return matchesFlowJoinTrue(lines, headerIndex, rest);
        }
        if (!rest.isEmpty()) {
            return INLINE_JOIN_TRUE.matcher(rest).find();
        }
        return hasChildJoinTrue(lines, headerIndex, baseIndent);
    }

    private static boolean hasChildJoinTrue(String[] lines, int headerIndex, int baseIndent) {
        for (int j = headerIndex + 1; j < lines.length; j++) {
            String child = stripComment(lines[j]);
            if (child.isBlank()) continue;
            if (leadingSpaces(child) <= baseIndent) break;
            if (child.trim().matches("join-classpath\\s*:\\s*true")) return true;
        }
        return false;
    }

    private static boolean matchesFlowJoinTrue(String[] lines, int startLine, String firstRest) {
        StringBuilder flow = new StringBuilder(firstRest);
        int depth = braceDelta(firstRest);
        for (int j = startLine + 1; j < lines.length && depth > 0; j++) {
            String next = stripComment(lines[j]).trim();
            if (next.isEmpty()) continue;
            flow.append(' ').append(next);
            depth += braceDelta(next);
        }
        return INLINE_JOIN_TRUE.matcher(flow.toString()).find();
    }

    private static int braceDelta(String s) {
        int delta = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') delta++;
            else if (c == '}') delta--;
        }
        return delta;
    }

    private static String stripAllComments(String text) {
        String[] lines = text.split("\\R");
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            out.append(stripComment(lines[i]));
        }
        return out.toString();
    }

    private static String stripComment(String line) {
        int hash = line.indexOf('#');
        return hash >= 0 ? line.substring(0, hash) : line;
    }

    private static int leadingSpaces(String line) {
        int count = 0;
        while (count < line.length() && line.charAt(count) == ' ') count++;
        return count;
    }

    private static List<String> collectCompileOnlyViolations(Project project) {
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
        return violations;
    }
}
