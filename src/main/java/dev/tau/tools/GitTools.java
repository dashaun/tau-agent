package dev.tau.tools;

import dev.tau.config.TauProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Read-only git awareness tools for the workspace repository. These never mutate the working
 * tree; mutating operations remain the model's job through {@code bash} (approval-gated).
 */
public class GitTools {

    private static final int HARD_TIMEOUT_SECONDS_CAP = 120;

    private final WorkspaceSandbox sandbox;
    private final TauProperties properties;

    public GitTools(WorkspaceSandbox sandbox, TauProperties properties) {
        this.sandbox = sandbox;
        this.properties = properties;
    }

    /**
     * Result of a {@link #gitStatus()} invocation.
     *
     * @param success true when git ran successfully
     * @param error error message when success is false
     * @param repository true when the workspace is inside a git repository
     * @param branch branch summary line from {@code git status --branch} (may be null when detached)
     * @param changes porcelain status entries (staged, unstaged, untracked)
     * @param changeCount number of entries in {@code changes}
     */
    public record GitStatusResult(
            boolean success,
            String error,
            boolean repository,
            String branch,
            List<String> changes,
            int changeCount) {}

    /**
     * Result of a {@link #gitDiff(String, Boolean)} invocation.
     *
     * @param success true when git ran successfully
     * @param error error message when success is false
     * @param diff unified diff output (empty when there are no changes)
     * @param truncated true when the diff was cut to stay within the output budget
     * @param diffChars number of characters in {@code diff}
     */
    public record GitDiffResult(boolean success, String error, String diff, boolean truncated, int diffChars) {}

    @Tool(name = "gitStatus", description = """
            Show the git status of the workspace repository: current branch plus a porcelain \
            list of staged, unstaged, and untracked changes. Read-only; never mutates anything. \
            Returns repository=false when the workspace is not a git repository.""")
    public GitStatusResult gitStatus() {
        GitRun run = runGit(List.of("status", "--porcelain=v1", "--branch", "--untracked-files=normal"));
        if (!run.success()) {
            String stderr = run.stderr().isBlank() ? run.stdout() : run.stderr();
            boolean repository = !stderr.contains("not a git repository");
            return new GitStatusResult(false, stderr.isBlank() ? "git status failed" : stderr.trim(), repository, null, List.of(), 0);
        }
        String branch = null;
        List<String> changes = new ArrayList<>();
        for (String line : run.stdout().split("\n")) {
            String trimmed = line.stripTrailing();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith("## ")) {
                branch = trimmed.substring(3).trim();
                continue;
            }
            changes.add(trimmed);
        }
        return new GitStatusResult(true, null, true, branch, List.copyOf(changes), changes.size());
    }

    @Tool(name = "gitDiff", description = """
            Show a unified diff of changes in the workspace repository. Read-only. By default \
            diffs unstaged working-tree changes against the index; pass staged=true to diff the \
            index against HEAD. Optionally limit to one file or directory with path.""")
    public GitDiffResult gitDiff(
            @ToolParam(required = false, description = "Optional file or directory path to limit the diff to")
                    String path,
            @ToolParam(required = false, description = "True to diff staged changes (index vs HEAD)")
                    Boolean staged) {

        List<String> args = new ArrayList<>();
        args.add("diff");
        if (Boolean.TRUE.equals(staged)) {
            args.add("--cached");
        }
        if (path != null && !path.isBlank()) {
            String resolved;
            try {
                java.nio.file.Path target = sandbox.resolveSafe(path);
                resolved = sandbox.isWithinWorkspace(target) ? sandbox.relativize(target) : target.toString();
            } catch (SecurityException | IllegalArgumentException ex) {
                return new GitDiffResult(false, ex.getMessage(), "", false, 0);
            }
            args.add("--");
            args.add(resolved);
        }

        GitRun run = runGit(args);
        if (!run.success()) {
            String stderr = run.stderr().isBlank() ? run.stdout() : run.stderr();
            return new GitDiffResult(
                    false, stderr.isBlank() ? "git diff failed" : stderr.trim(), "", false, 0);
        }
        int budget = Math.max(1000, properties.maxOutputChars());
        String diff = run.stdout();
        boolean truncated = diff.length() > budget;
        if (truncated) {
            diff = diff.substring(0, budget) + "\n... (diff truncated)";
        }
        return new GitDiffResult(true, null, diff, truncated, diff.length());
    }

    private record GitRun(boolean success, String stdout, String stderr) {}

    private GitRun runGit(List<String> args) {
        List<String> command = new ArrayList<>(args.size() + 1);
        command.add("git");
        command.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(sandbox.root().toFile());
        builder.redirectErrorStream(false);
        long timeoutSeconds = Math.min(
                Math.max(properties.commandTimeoutSeconds(), 5), HARD_TIMEOUT_SECONDS_CAP);
        try {
            Process process = builder.start();
            StreamGobbler outGobbler = new StreamGobbler(process.getInputStream());
            StreamGobbler errGobbler = new StreamGobbler(process.getErrorStream());
            Thread outThread = Thread.ofVirtual().name("tau-git-out").start(outGobbler);
            Thread errThread = Thread.ofVirtual().name("tau-git-err").start(errGobbler);
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                outThread.join(2000);
                errThread.join(2000);
                return new GitRun(false, outGobbler.output(), "git command timed out after " + timeoutSeconds + "s");
            }
            outThread.join(5000);
            errThread.join(5000);
            return new GitRun(process.exitValue() == 0, outGobbler.output(), errGobbler.output());
        } catch (IOException ex) {
            return new GitRun(false, "", "Failed to run git: " + ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new GitRun(false, "", "git command interrupted");
        }
    }

    private static final class StreamGobbler implements Runnable {

        private final java.io.InputStream inputStream;
        private final StringBuilder buffer = new StringBuilder();

        private StreamGobbler(java.io.InputStream inputStream) {
            this.inputStream = inputStream;
        }

        @Override
        public void run() {
            try (inputStream) {
                byte[] chunk = new byte[8192];
                int read;
                while ((read = inputStream.read(chunk)) != -1) {
                    synchronized (buffer) {
                        buffer.append(new String(chunk, 0, read, StandardCharsets.UTF_8));
                    }
                    if (buffer.length() > 2_000_000) {
                        // Stop accumulating far-beyond-budget output.
                        break;
                    }
                }
            } catch (IOException ignored) {
                // Process exited or stream closed; keep whatever was captured.
            }
        }

        private String output() {
            synchronized (buffer) {
                return buffer.toString();
            }
        }
    }
}