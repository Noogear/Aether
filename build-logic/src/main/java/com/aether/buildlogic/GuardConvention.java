package com.aether.buildlogic;

import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.tasks.Exec;

import java.io.File;

/**
 * Wires {@code scripts/aether-guard.mjs --profile v3-strict} directly into the root Gradle verification lifecycle.
 */
public final class GuardConvention implements Plugin<Project> {

    @Override
    public void apply(Project root) {
        File workspaceRoot = root.getProjectDir().getParentFile();
        File guardScript = new File(workspaceRoot, "scripts/aether-guard.mjs");

        var verifyConstitution = root.getTasks().register("verifyAetherConstitution", Exec.class, task -> {
            task.setGroup("verification");
            task.setDescription("Runs Aether V3 zero-tolerance architecture, sinking, NMS, performance & concurrency guard.");
            task.doFirst(ignored -> {
                if (!guardScript.isFile()) {
                    throw new GradleException("Missing Aether guard script: " + guardScript.getAbsolutePath());
                }
            });
            task.setWorkingDir(workspaceRoot);
            task.commandLine(
                    "node",
                    guardScript.getAbsolutePath(),
                    "--profile", "v3-strict",
                    "--root", root.getProjectDir().getAbsolutePath(),
                    "--fail-on", "error"
            );
        });

        root.getTasks().matching(t -> t.getName().equals("check")).configureEach(c -> c.dependsOn(verifyConstitution));
    }
}
