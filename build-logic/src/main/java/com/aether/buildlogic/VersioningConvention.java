package com.aether.buildlogic;

import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Root Gradle convention assigning independent deliverable-scoped CalVer versions ({@code YY.M.N} /
 * {@code YY.M.N-dev.<commits>[.dirty]}) from namespaced Git tags and registering release tasks.
 */
public final class VersioningConvention implements Plugin<Project> {

    private static final String GLOBAL_OVERRIDE_PROP = "aetherVersion";
    private static final String UNIT_OVERRIDE_DOT_PREFIX = "aetherVersion.";
    private static final String UNIT_OVERRIDE_UNDERSCORE_PREFIX = "aetherVersion_";
    private static final String FALLBACK_PROP = "fallbackVersion";

    @Override
    public void apply(Project root) {
        if (root != root.getRootProject()) {
            throw new GradleException("com.aether.versioning must only be applied to the root project.");
        }

        String groupValue = root.property("group").toString();
        AetherVersionResolver resolver = createResolver(root);

        Map<ReleaseUnit, List<Project>> unitsToProjects = new TreeMap<>();
        for (Project sub : root.getSubprojects()) {
            if (!sub.getChildProjects().isEmpty()) {
                continue;
            }
            ReleaseUnit unit = ReleaseUnit.forProjectPath(sub.getPath());
            unitsToProjects.computeIfAbsent(unit, ignored -> new ArrayList<>()).add(sub);
        }

        Map<ReleaseUnit, AetherVersionResolver.ResolvedVersion> resolvedByUnit = new LinkedHashMap<>();
        for (ReleaseUnit unit : unitsToProjects.keySet()) {
            resolvedByUnit.put(unit, resolver.resolve(unit));
        }

        AetherVersionResolver.ResolvedVersion rootResolved = resolvedByUnit.computeIfAbsent(
                ReleaseUnit.AETHER_LIB, resolver::resolve
        );
        root.setGroup(groupValue);
        root.setVersion(rootResolved.version());

        for (Project sub : root.getSubprojects()) {
            ReleaseUnit unit = ReleaseUnit.forProjectPath(sub.getPath());
            sub.setGroup(unit.moduleGroup(groupValue));
            AetherVersionResolver.ResolvedVersion resolved = resolvedByUnit.computeIfAbsent(unit, resolver::resolve);
            sub.setVersion(resolved.version());
        }

        registerPrintVersionsTask(root, unitsToProjects);
        registerReleaseTagTask(root, unitsToProjects);
        registerReleaseChangedTagsTask(root, unitsToProjects);
    }

    private static AetherVersionResolver createResolver(Project root) {
        String fallback = optionalProperty(root, FALLBACK_PROP);
        String globalOverride = optionalProperty(root, GLOBAL_OVERRIDE_PROP);
        Map<String, String> unitOverrides = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : root.getProperties().entrySet()) {
            String key = entry.getKey();
            if (entry.getValue() == null) {
                continue;
            }
            String unitId = null;
            if (key.startsWith(UNIT_OVERRIDE_DOT_PREFIX)) {
                unitId = key.substring(UNIT_OVERRIDE_DOT_PREFIX.length()).trim();
            } else if (key.startsWith(UNIT_OVERRIDE_UNDERSCORE_PREFIX)) {
                unitId = key.substring(UNIT_OVERRIDE_UNDERSCORE_PREFIX.length()).trim();
            }
            if (unitId != null && !unitId.isEmpty()) {
                String val = entry.getValue().toString().trim();
                if (!val.isEmpty()) {
                    unitOverrides.put(unitId, val);
                }
            }
        }
        GitRepoClient git = new GitRepoClient.ProcessGitRepoClient(root.getProjectDir());
        return new AetherVersionResolver(git, YearMonth.now(), fallback, globalOverride, unitOverrides);
    }

    private static void registerPrintVersionsTask(Project root, Map<ReleaseUnit, List<Project>> unitsToProjects) {
        root.getTasks().register("printVersions", task -> {
            task.setGroup("versioning");
            task.setDescription("Prints deliverable-scoped CalVer versions and Git tag status for all release units.");
            task.doLast(ignored -> {
                AetherVersionResolver fresh = createResolver(root);
                StringBuilder out = new StringBuilder();
                out.append("\nAether Deliverable Versions (CalVer YY.M.N | Git Tag A2):\n");
                out.append(String.format(
                        Locale.ROOT,
                        "  %-16s %-24s %-10s %-20s %-8s %-20s %s%n",
                        "DELIVERABLE", "VERSION", "STATUS", "LATEST TAG", "AHEAD", "NEXT TAG", "MODULES"
                ));
                out.append("  ").append("-".repeat(120)).append('\n');
                for (Map.Entry<ReleaseUnit, List<Project>> entry : unitsToProjects.entrySet()) {
                    ReleaseUnit unit = entry.getKey();
                    AetherVersionResolver.ResolvedVersion rv = fresh.resolve(unit);
                    List<String> modulePaths = entry.getValue().stream().map(Project::getPath).sorted().toList();
                    out.append(String.format(
                            Locale.ROOT,
                            "  %-16s %-24s %-10s %-20s %-8d %-20s %s%n",
                            unit.id(),
                            rv.version(),
                            rv.statusDisplay(),
                            rv.latestTagDisplay(),
                            rv.commitsAhead(),
                            rv.nextRelease().toTag(unit.id()),
                            String.join(", ", modulePaths)
                    ));
                }
                root.getLogger().lifecycle(out.toString());
            });
        });
    }

    private static void registerReleaseTagTask(Project root, Map<ReleaseUnit, List<Project>> unitsToProjects) {
        root.getTasks().register("releaseTag", task -> {
            task.setGroup("versioning");
            task.setDescription(
                    "Creates the next CalVer annotated Git tag for -Ptarget=<id|path|pluginName> "
                            + "(optional: -PdryRun=true, -Pforce=true)."
            );
            task.doLast(ignored -> {
                String rawTarget = optionalProperty(root, "target");
                if (rawTarget == null || rawTarget.isBlank()) {
                    String available = String.join(", ", unitsToProjects.keySet().stream().map(ReleaseUnit::id).toList());
                    throw new GradleException(
                            "Missing -Ptarget=<deliverable>. Available deliverables: " + available
                                    + " (example: -Ptarget=economy or -Ptarget=aether-lib,economy)"
                    );
                }
                boolean dryRun = booleanProperty(root, "dryRun");
                boolean force = booleanProperty(root, "force");
                Set<ReleaseUnit> targets = resolveTargets(rawTarget, unitsToProjects);
                AetherVersionResolver fresh = createResolver(root);

                // Validate all targets before tagging any so partial failures never occur
                List<AetherVersionResolver.ReleasePlan> plans = new ArrayList<>();
                for (ReleaseUnit unit : targets) {
                    try {
                        plans.add(fresh.planRelease(unit, force));
                    } catch (IllegalStateException ex) {
                        throw new GradleException(ex.getMessage(), ex);
                    }
                }
                applyPlans(root, fresh, plans, dryRun);
            });
        });
    }

    private static void registerReleaseChangedTagsTask(Project root, Map<ReleaseUnit, List<Project>> unitsToProjects) {
        root.getTasks().register("releaseChangedTags", task -> {
            task.setGroup("versioning");
            task.setDescription(
                    "Creates next CalVer annotated Git tags for all deliverables with unreleased commits "
                            + "(optional: -PdryRun=true)."
            );
            task.doLast(ignored -> {
                boolean dryRun = booleanProperty(root, "dryRun");
                AetherVersionResolver fresh = createResolver(root);
                List<AetherVersionResolver.ReleasePlan> plans = new ArrayList<>();
                for (ReleaseUnit unit : unitsToProjects.keySet()) {
                    try {
                        plans.add(fresh.planRelease(unit, false));
                    } catch (IllegalStateException ex) {
                        throw new GradleException(ex.getMessage(), ex);
                    }
                }
                applyPlans(root, fresh, plans, dryRun);
            });
        });
    }

    private static void applyPlans(
            Project root,
            AetherVersionResolver resolver,
            List<AetherVersionResolver.ReleasePlan> plans,
            boolean dryRun
    ) {
        int created = 0;
        for (AetherVersionResolver.ReleasePlan plan : plans) {
            if (plan.skipped()) {
                root.getLogger().lifecycle("  [SKIP]    {} -> {}", plan.unit().id(), plan.skipReason());
                continue;
            }
            if (dryRun) {
                root.getLogger().lifecycle(
                        "  [DRY-RUN] {} -> {} ({})", plan.unit().id(), plan.tagName(), plan.tagMessage()
                );
            } else {
                resolver.applyPlan(plan);
                root.getLogger().lifecycle(
                        "  [TAGGED]  {} -> {} ({})", plan.unit().id(), plan.tagName(), plan.tagMessage()
                );
            }
            created++;
        }
        if (created == 0) {
            root.getLogger().lifecycle("No deliverables required a new release tag.");
        } else if (!dryRun) {
            root.getLogger().lifecycle("Created {} annotated release tag(s). Push with: git push --follow-tags", created);
        }
    }

    private static Set<ReleaseUnit> resolveTargets(String rawTarget, Map<ReleaseUnit, List<Project>> unitsToProjects) {
        Set<ReleaseUnit> matched = new LinkedHashSet<>();
        for (String token : rawTarget.split(",")) {
            String query = token.trim();
            if (query.isEmpty()) {
                continue;
            }
            ReleaseUnit found = findSingleTarget(query, unitsToProjects);
            if (found == null) {
                String available = String.join(", ", unitsToProjects.keySet().stream().map(ReleaseUnit::id).toList());
                throw new GradleException("Unknown release target '" + query + "'. Available: " + available);
            }
            matched.add(found);
        }
        if (matched.isEmpty()) {
            throw new GradleException("No valid release targets parsed from -Ptarget=" + rawTarget);
        }
        return matched;
    }

    private static ReleaseUnit findSingleTarget(String query, Map<ReleaseUnit, List<Project>> unitsToProjects) {
        String lower = query.toLowerCase(Locale.ROOT);
        for (Map.Entry<ReleaseUnit, List<Project>> entry : unitsToProjects.entrySet()) {
            ReleaseUnit unit = entry.getKey();
            if (unit.id().equalsIgnoreCase(query)) {
                return unit;
            }
            for (Project project : entry.getValue()) {
                if (project.getPath().equalsIgnoreCase(query) || project.getName().equalsIgnoreCase(query)) {
                    return unit;
                }
                AetherPluginExtension ext = project.getExtensions().findByType(AetherPluginExtension.class);
                if (ext != null && ext.getPluginName().isPresent()) {
                    String pluginName = ext.getPluginName().get();
                    if (pluginName.equalsIgnoreCase(query)
                            || pluginName.toLowerCase(Locale.ROOT).equals("aether" + lower)) {
                        return unit;
                    }
                }
            }
        }
        return null;
    }

    private static String optionalProperty(Project root, String name) {
        Object val = root.findProperty(name);
        return val == null ? null : val.toString();
    }

    private static boolean booleanProperty(Project root, String name) {
        String val = optionalProperty(root, name);
        return val != null && Boolean.parseBoolean(val.trim());
    }
}
