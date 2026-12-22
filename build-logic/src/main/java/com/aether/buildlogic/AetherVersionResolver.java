package com.aether.buildlogic;

import java.time.YearMonth;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Resolves deliverable-scoped short-year CalVer versions ({@code YY.M.N} / {@code YY.M.N-dev.<commits>[.dirty]})
 * from namespaced Git release tags ({@code <releaseId>/<YY.M.N>}).
 */
public final class AetherVersionResolver {

    public static final String DEFAULT_FALLBACK_VERSION = "26.12.1-dev.0";

    private final GitRepoClient git;
    private final YearMonth nowYearMonth;
    private final String fallbackVersion;
    private final String globalOverride;
    private final Map<String, String> unitOverrides;

    public AetherVersionResolver(
            GitRepoClient git,
            YearMonth nowYearMonth,
            String fallbackVersion,
            String globalOverride,
            Map<String, String> unitOverrides
    ) {
        this.git = Objects.requireNonNull(git, "git");
        this.nowYearMonth = Objects.requireNonNull(nowYearMonth, "nowYearMonth");
        this.fallbackVersion = (fallbackVersion == null || fallbackVersion.isBlank())
                ? DEFAULT_FALLBACK_VERSION
                : fallbackVersion.trim();
        this.globalOverride = (globalOverride == null || globalOverride.isBlank()) ? null : globalOverride.trim();
        this.unitOverrides = unitOverrides == null ? Map.of() : Map.copyOf(unitOverrides);
    }

    /** Resolves the current build version and status metadata for {@code unit}. */
    public ResolvedVersion resolve(ReleaseUnit unit) {
        Objects.requireNonNull(unit, "unit");

        String explicit = unitOverrides.get(unit.id());
        if (explicit == null || explicit.isBlank()) {
            explicit = globalOverride;
        }
        if (explicit != null && !explicit.isBlank()) {
            String trimmed = explicit.trim();
            CalVer parsed = CalVer.parse(trimmed).orElse(null);
            CalVer next = parsed != null ? parsed.nextFor(nowYearMonth) : CalVer.initialFor(nowYearMonth);
            return new ResolvedVersion(unit, trimmed, parsed, next, 0, false, parsed != null, "override");
        }

        if (!git.isGitRepo()) {
            CalVer next = CalVer.initialFor(nowYearMonth);
            return new ResolvedVersion(unit, fallbackVersion, null, next, 0, false, false, "fallback");
        }

        boolean dirty = git.isDirty(unit.scopePaths());
        if (!git.hasHead()) {
            CalVer initial = CalVer.initialFor(nowYearMonth);
            String ver = formatDevVersion(initial, 0, dirty);
            return new ResolvedVersion(unit, ver, null, initial, 0, dirty, false, "dev");
        }

        CalVer latestMerged = findHighestTag(unit.id(), git.listMergedTags(unit.id())).orElse(null);
        CalVer latestAll = findHighestTag(unit.id(), git.listAllTags(unit.id())).orElse(latestMerged);
        String sinceTag = latestMerged == null ? null : latestMerged.toTag(unit.id());
        int commitsAhead = git.countCommits(sinceTag, unit.scopePaths());

        CalVer nextReleaseForNow = latestAll == null
                ? CalVer.initialFor(nowYearMonth)
                : latestAll.nextFor(nowYearMonth);

        if (latestMerged != null && commitsAhead == 0 && !dirty) {
            return new ResolvedVersion(
                    unit,
                    latestMerged.toString(),
                    latestMerged,
                    nextReleaseForNow,
                    0,
                    false,
                    true,
                    "tag"
            );
        }

        YearMonth lastCommitYm = git.latestCommitYearMonth(unit.scopePaths()).orElse(nowYearMonth);
        YearMonth devYm = (dirty || commitsAhead == 0) ? max(lastCommitYm, nowYearMonth) : lastCommitYm;
        CalVer devBase = latestMerged == null ? CalVer.initialFor(devYm) : latestMerged.nextFor(devYm);
        String version = formatDevVersion(devBase, commitsAhead, dirty);
        return new ResolvedVersion(unit, version, latestMerged, nextReleaseForNow, commitsAhead, dirty, false, "dev");
    }

    /**
     * Plans the next annotated Git release tag for {@code unit}.
     * Rejects dirty working trees inside {@code unit.scopePaths()} to prevent tagging uncommitted edits.
     */
    public ReleasePlan planRelease(ReleaseUnit unit, boolean force) {
        Objects.requireNonNull(unit, "unit");
        if (!git.isGitRepo()) {
            throw new IllegalStateException("Cannot release '" + unit.id() + "': directory is not a Git repository.");
        }
        if (!git.hasHead()) {
            throw new IllegalStateException("Cannot release '" + unit.id() + "': Git repository has no commits yet.");
        }
        if (git.isDirty(unit.scopePaths())) {
            throw new IllegalStateException(
                    "Cannot release '" + unit.id() + "': uncommitted changes exist under "
                            + unit.scopePaths() + ". Commit or stash them before creating a release tag."
            );
        }

        CalVer latestMerged = findHighestTag(unit.id(), git.listMergedTags(unit.id())).orElse(null);
        CalVer latestAll = findHighestTag(unit.id(), git.listAllTags(unit.id())).orElse(latestMerged);
        String sinceTag = latestMerged == null ? null : latestMerged.toTag(unit.id());
        int commitsAhead = git.countCommits(sinceTag, unit.scopePaths());

        if (latestMerged != null && commitsAhead == 0 && !force) {
            return new ReleasePlan(
                    unit,
                    latestMerged,
                    latestMerged,
                    latestMerged.toTag(unit.id()),
                    0,
                    true,
                    "No new commits under " + unit.scopePaths() + " since " + latestMerged.toTag(unit.id()),
                    ""
            );
        }

        if (latestMerged == null && commitsAhead == 0 && !force) {
            return new ReleasePlan(
                    unit,
                    null,
                    CalVer.initialFor(nowYearMonth),
                    CalVer.initialFor(nowYearMonth).toTag(unit.id()),
                    0,
                    true,
                    "No commits found under " + unit.scopePaths(),
                    ""
            );
        }

        CalVer nextVer = latestAll == null ? CalVer.initialFor(nowYearMonth) : latestAll.nextFor(nowYearMonth);
        String tagName = nextVer.toTag(unit.id());
        String summary = latestMerged == null
                ? "Release " + unit.id() + " " + nextVer + " (initial release, " + commitsAhead + " commit(s))"
                : "Release " + unit.id() + " " + nextVer + " (" + commitsAhead + " commit(s) since "
                        + latestMerged.toTag(unit.id()) + ")";
        return new ReleasePlan(unit, latestMerged, nextVer, tagName, commitsAhead, false, "", summary);
    }

    /** Executes {@link #planRelease(ReleaseUnit, boolean)} and creates the annotated Git tag unless {@code dryRun}. */
    public ReleasePlan executeRelease(ReleaseUnit unit, boolean force, boolean dryRun) {
        ReleasePlan plan = planRelease(unit, force);
        if (!plan.skipped() && !dryRun) {
            applyPlan(plan);
        }
        return plan;
    }

    /** Creates the annotated Git tag described by an already validated non-skipped {@code plan}. */
    public void applyPlan(ReleasePlan plan) {
        Objects.requireNonNull(plan, "plan");
        if (!plan.skipped()) {
            git.createAnnotatedTag(plan.tagName(), plan.tagMessage());
        }
    }

    private static Optional<CalVer> findHighestTag(String tagPrefix, List<String> tags) {
        return tags.stream()
                .map(tag -> CalVer.parseTag(tagPrefix, tag))
                .flatMap(Optional::stream)
                .max(Comparator.naturalOrder());
    }

    private static String formatDevVersion(CalVer base, int commitsAhead, boolean dirty) {
        return base + "-dev." + commitsAhead + (dirty ? ".dirty" : "");
    }

    private static YearMonth max(YearMonth a, YearMonth b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    /** Resolved build-time version and Git provenance for one {@link ReleaseUnit}. */
    public record ResolvedVersion(
            ReleaseUnit unit,
            String version,
            CalVer latestTag,
            CalVer nextRelease,
            int commitsAhead,
            boolean dirty,
            boolean released,
            String source
    ) {
        public String latestTagDisplay() {
            return latestTag == null ? "-" : latestTag.toTag(unit.id());
        }

        public String statusDisplay() {
            if ("override".equals(source)) {
                return "OVERRIDE";
            }
            if ("fallback".equals(source)) {
                return "FALLBACK";
            }
            if (released) {
                return "RELEASED";
            }
            return dirty ? "DIRTY" : "DEV";
        }
    }

    /** Planned or executed Git release tag transition for one {@link ReleaseUnit}. */
    public record ReleasePlan(
            ReleaseUnit unit,
            CalVer previousTag,
            CalVer targetVersion,
            String tagName,
            int commitsAhead,
            boolean skipped,
            String skipReason,
            String tagMessage
    ) {}
}
