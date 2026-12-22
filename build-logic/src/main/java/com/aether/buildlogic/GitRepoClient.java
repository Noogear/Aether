package com.aether.buildlogic;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Minimal Git repository inspector and tagger used for deliverable-scoped CalVer versioning.
 */
public interface GitRepoClient {

    boolean isGitRepo();

    boolean hasHead();

    List<String> listMergedTags(String tagPrefix);

    List<String> listAllTags(String tagPrefix);

    int countCommits(String fromTagOrNull, List<String> scopePaths);

    Optional<YearMonth> latestCommitYearMonth(List<String> scopePaths);

    boolean isDirty(List<String> scopePaths);

    void createAnnotatedTag(String tagName, String message);

    /**
     * Process-backed {@link GitRepoClient} executing {@code git -C <repoDir> ...}.
     */
    final class ProcessGitRepoClient implements GitRepoClient {

        private static final long TIMEOUT_SECONDS = 15L;
        private final File repoDir;

        public ProcessGitRepoClient(File repoDir) {
            this.repoDir = repoDir;
        }

        @Override
        public boolean isGitRepo() {
            CommandResult result = exec(List.of("rev-parse", "--is-inside-work-tree"));
            return result.exitCode == 0 && "true".equals(result.output.trim());
        }

        @Override
        public boolean hasHead() {
            return exec(List.of("rev-parse", "--verify", "HEAD")).exitCode == 0;
        }

        @Override
        public List<String> listMergedTags(String tagPrefix) {
            return readLines(exec(List.of("tag", "--merged", "HEAD", "--list", tagPrefix + "/*")));
        }

        @Override
        public List<String> listAllTags(String tagPrefix) {
            return readLines(exec(List.of("tag", "--list", tagPrefix + "/*")));
        }

        @Override
        public int countCommits(String fromTagOrNull, List<String> scopePaths) {
            List<String> args = new ArrayList<>();
            args.add("rev-list");
            args.add("--count");
            args.add(fromTagOrNull == null ? "HEAD" : fromTagOrNull + "..HEAD");
            args.add("--");
            args.addAll(scopePaths);
            CommandResult result = exec(args);
            if (result.exitCode != 0) {
                return 0;
            }
            String text = result.output.trim();
            if (text.isEmpty()) {
                return 0;
            }
            return Integer.parseInt(text);
        }

        @Override
        public Optional<YearMonth> latestCommitYearMonth(List<String> scopePaths) {
            List<String> args = new ArrayList<>();
            args.add("log");
            args.add("-1");
            args.add("--format=%cI");
            args.add("--");
            args.addAll(scopePaths);
            CommandResult result = exec(args);
            if (result.exitCode != 0) {
                return Optional.empty();
            }
            String iso = result.output.trim();
            if (iso.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(YearMonth.from(OffsetDateTime.parse(iso)));
        }

        @Override
        public boolean isDirty(List<String> scopePaths) {
            List<String> args = new ArrayList<>();
            args.add("status");
            args.add("--porcelain");
            args.add("--untracked-files=normal");
            args.add("--");
            args.addAll(scopePaths);
            CommandResult result = exec(args);
            return result.exitCode == 0 && !result.output.trim().isEmpty();
        }

        @Override
        public void createAnnotatedTag(String tagName, String message) {
            CommandResult result = exec(List.of("tag", "-a", tagName, "-m", message));
            if (result.exitCode != 0) {
                throw new IllegalStateException(
                        "Failed to create git tag '" + tagName + "': " + result.output.trim()
                );
            }
        }

        private List<String> readLines(CommandResult result) {
            if (result.exitCode != 0 || result.output.isBlank()) {
                return List.of();
            }
            String[] raw = result.output.split("\\R");
            List<String> lines = new ArrayList<>(raw.length);
            for (String line : raw) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    lines.add(trimmed);
                }
            }
            return lines;
        }

        private CommandResult exec(List<String> gitArgs) {
            List<String> cmd = new ArrayList<>(gitArgs.size() + 3);
            cmd.add("git");
            cmd.add("-C");
            cmd.add(repoDir.getAbsolutePath());
            cmd.addAll(gitArgs);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            try {
                Process process = pb.start();
                String output = readAll(process.getInputStream());
                boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    return new CommandResult(-1, "Timed out running git " + String.join(" ", gitArgs));
                }
                return new CommandResult(process.exitValue(), output);
            } catch (IOException ex) {
                return new CommandResult(-1, ex.getMessage() == null ? "git IO failure" : ex.getMessage());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return new CommandResult(-1, "Interrupted running git");
            }
        }

        private static String readAll(InputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8);
        }

        private record CommandResult(int exitCode, String output) {}
    }
}
