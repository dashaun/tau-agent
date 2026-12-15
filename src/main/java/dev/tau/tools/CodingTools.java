package dev.tau.tools;

import dev.tau.config.TauProperties;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Core coding-agent tools exposed to Spring AI via {@code @Tool}.
 * All file operations are strictly confined to the workspace root and configured allowed roots;
 * shell operations run in the workspace root directory.
 */
public class CodingTools {

    /**
     * Central registry of read-only tools that skip approval gating. The git tools live in
     * {@link GitTools} but are listed here so every consumer of {@link #isReadOnly(String)} sees
     * one authoritative set.
     */
    public static final Set<String> READ_ONLY_TOOLS =
            Set.of("readFile", "listFiles", "searchText", "gitStatus", "gitDiff");

    private static final Set<String> IGNORED_DIRS = Set.of(".git", "target", "node_modules", ".idea");
    private static final int DEFAULT_LIST_DEPTH = 4;
    private static final long MAX_SEARCH_FILE_BYTES = 2 * 1024 * 1024; // 2 MiB
    private static final int MAX_BASH_TIMEOUT_SECONDS = 600;

    private final WorkspaceSandbox sandbox;
    private final TauProperties properties;
    private final BashOutputSink bashOutputSink;

    public CodingTools(WorkspaceSandbox sandbox, TauProperties properties) {
        this(sandbox, properties, new BashOutputSink());
    }

    public CodingTools(WorkspaceSandbox sandbox, TauProperties properties, BashOutputSink bashOutputSink) {
        this.sandbox = sandbox;
        this.properties = properties;
        this.bashOutputSink = bashOutputSink == null ? new BashOutputSink() : bashOutputSink;
    }

    public static boolean isReadOnly(String toolName) {
        return toolName != null && READ_ONLY_TOOLS.contains(toolName);
    }

    // -------------------------------------------------------------------------
    // Structured Java 25 Tool Output Records
    // -------------------------------------------------------------------------

    public record ReadFileResult(
            String path,
            int startLine,
            int endLine,
            int totalLines,
            boolean truncated,
            String content,
            String error) {}

    public record WriteFileResult(
            String path, int bytesWritten, boolean createdParentDirs, boolean success, String message) {}

    public record EditFileResult(String path, boolean success, String message) {}

    public record ListFilesResult(
            String directory, int maxDepth, int count, List<String> entries, String error) {}

    public record SearchTextResult(
            String query,
            String directory,
            int matchCount,
            boolean truncated,
            List<String> matches,
            String error) {}

    public record BashResult(
            String command, int exitCode, boolean timedOut, boolean truncated, String output, String error) {}

    // -------------------------------------------------------------------------
    // @Tool Methods
    // -------------------------------------------------------------------------

    @Tool(
            name = "readFile",
            description =
                    "Read a text file from the workspace or a configured allowed root with 1-based line numbers. "
                            + "If startLine and endLine are omitted, reads from line 1 up to 500 lines.")
    public ReadFileResult readFile(
            @ToolParam(description = "Path to the file (relative to the workspace, or an absolute or ~/ path within an allowed root)")
                    String path,
            @ToolParam(required = false, description = "Optional 1-based starting line number (inclusive)")
                    Integer startLine,
            @ToolParam(required = false, description = "Optional 1-based ending line number (inclusive)")
                    Integer endLine) {
        try {
            Path target = sandbox.resolveSafe(path);

            if (!Files.exists(target)) {
                return new ReadFileResult(path, 0, 0, 0, false, "", "File not found: " + path);
            }
            if (Files.isDirectory(target)) {
                return new ReadFileResult(path, 0, 0, 0, false, "", "Path is a directory, not a file: " + path);
            }
            if (isBinaryFile(target)) {
                return new ReadFileResult(path, 0, 0, 0, false, "", "File appears to be binary: " + path);
            }

            List<String> allLines = Files.readAllLines(target, StandardCharsets.UTF_8);
            int totalLines = allLines.size();
            if (totalLines == 0) {
                return new ReadFileResult(sandbox.relativize(target), 0, 0, 0, false, "", null);
            }

            int defaultWindow = properties.defaultReadLines();
            int from = (startLine == null || startLine < 1) ? 1 : startLine;
            int to;
            if (endLine == null) {
                to = Math.min(totalLines, from + defaultWindow - 1);
            } else {
                to = Math.min(totalLines, Math.max(from, endLine));
            }

            if (from > totalLines) {
                return new ReadFileResult(
                        sandbox.relativize(target),
                        from,
                        totalLines,
                        totalLines,
                        false,
                        "",
                        "startLine %d exceeds file length (%d lines)".formatted(from, totalLines));
            }

            int width = String.valueOf(to).length();
            StringBuilder sb = new StringBuilder();
            for (int lineNum = from; lineNum <= to; lineNum++) {
                sb.append(String.format("%" + width + "d: %s%n", lineNum, allLines.get(lineNum - 1)));
            }

            boolean truncated = (endLine == null && to < totalLines);
            return new ReadFileResult(
                    sandbox.relativize(target), from, to, totalLines, truncated, sb.toString(), null);
        } catch (SecurityException | IllegalArgumentException ex) {
            return new ReadFileResult(path, 0, 0, 0, false, "", ex.getMessage());
        } catch (IOException ex) {
            return new ReadFileResult(path, 0, 0, 0, false, "", "Failed to read file: " + ex.getMessage());
        }
    }

    @Tool(
            name = "writeFile",
            description =
                    "Create or overwrite a file in the workspace or a configured allowed root with the given UTF-8 content, "
                            + "creating parent directories if needed.")
    public WriteFileResult writeFile(
            @ToolParam(description = "Path to the file (relative to the workspace, or an absolute or ~/ path within an allowed root)")
                    String path,
            @ToolParam(description = "Full UTF-8 text content to write to the file") String content) {
        try {
            Path target = sandbox.resolveSafe(path);

            if (Files.exists(target) && Files.isDirectory(target)) {
                return new WriteFileResult(path, 0, false, false, "Cannot overwrite a directory: " + path);
            }

            Path parent = target.getParent();
            boolean createdDirs = false;
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
                createdDirs = true;
            }

            String safeContent = content == null ? "" : content;
            byte[] bytes = safeContent.getBytes(StandardCharsets.UTF_8);
            Files.write(target, bytes);

            String relPath = sandbox.relativize(target);
            return new WriteFileResult(
                    relPath, bytes.length, createdDirs, true, "Wrote %d bytes to %s".formatted(bytes.length, relPath));
        } catch (SecurityException | IllegalArgumentException ex) {
            return new WriteFileResult(path, 0, false, false, ex.getMessage());
        } catch (IOException ex) {
            return new WriteFileResult(path, 0, false, false, "Failed to write file: " + ex.getMessage());
        }
    }

    @Tool(
            name = "editFile",
            description =
                    "Replace an exact unique occurrence of targetText with replacementText in a file within the workspace or a configured allowed root. "
                            + "Fails if targetText is not found or matches more than once.")
    public EditFileResult editFile(
            @ToolParam(description = "Path to the file (relative to the workspace, or an absolute or ~/ path within an allowed root)")
                    String path,
            @ToolParam(description = "Exact text block to find (must match exactly once)") String targetText,
            @ToolParam(description = "Replacement text to substitute for targetText") String replacementText) {
        try {
            if (targetText == null || targetText.isEmpty()) {
                return new EditFileResult(path, false, "targetText must not be empty.");
            }

            Path target = sandbox.resolveSafe(path);

            if (!Files.exists(target)) {
                return new EditFileResult(path, false, "File not found: " + path);
            }
            if (Files.isDirectory(target)) {
                return new EditFileResult(path, false, "Path is a directory, not a file: " + path);
            }

            String existing = Files.readString(target, StandardCharsets.UTF_8);
            int firstIdx = existing.indexOf(targetText);
            if (firstIdx < 0) {
                return fuzzyEditHint(target, existing, targetText);
            }

            int secondIdx = existing.indexOf(targetText, firstIdx + 1);
            if (secondIdx >= 0) {
                int count = countOccurrences(existing, targetText);
                return new EditFileResult(
                        sandbox.relativize(target),
                        false,
                        "Edit failed: targetText matched %d times in %s; provide more surrounding context so it matches uniquely."
                                .formatted(count, sandbox.relativize(target)));
            }

            String safeReplacement = replacementText == null ? "" : replacementText;
            String updated = existing.substring(0, firstIdx)
                    + safeReplacement
                    + existing.substring(firstIdx + targetText.length());
            Files.writeString(target, updated, StandardCharsets.UTF_8);

            String relPath = sandbox.relativize(target);
            return new EditFileResult(relPath, true, "Successfully updated " + relPath);
        } catch (SecurityException | IllegalArgumentException ex) {
            return new EditFileResult(path, false, ex.getMessage());
        } catch (IOException ex) {
            return new EditFileResult(path, false, "Failed to edit file: " + ex.getMessage());
        }
    }

    /**
     * Self-healing hint for a failed exact {@code editFile} match. When the requested text is not
     * found verbatim, this searches for a whitespace-insensitive (trailing-whitespace-stripped,
     * per-line) match and reports the line numbers plus the actual file content at those locations,
     * so the model can retry with the exact text instead of guessing.
     */
    private EditFileResult fuzzyEditHint(Path target, String existing, String targetText) {
        String relPath = sandbox.relativize(target);
        List<String> fileLines = existing.lines().toList();
        List<String> wantedLines = targetText.lines().toList();
        if (wantedLines.isEmpty() || fileLines.isEmpty() || wantedLines.size() > fileLines.size()) {
            return new EditFileResult(relPath, false, "Edit failed: targetText was not found in " + relPath);
        }

        List<String> trimmedFile = fileLines.stream().map(String::stripTrailing).toList();
        List<String> trimmedWanted = wantedLines.stream().map(String::stripTrailing).toList();
        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i + trimmedWanted.size() <= trimmedFile.size(); i++) {
            boolean matches = true;
            for (int j = 0; j < trimmedWanted.size(); j++) {
                if (!trimmedFile.get(i + j).equals(trimmedWanted.get(j))) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                candidates.add(i);
            }
        }

        if (candidates.isEmpty()) {
            return new EditFileResult(
                    relPath,
                    false,
                    "Edit failed: targetText was not found in " + relPath
                            + " even ignoring trailing whitespace. Re-read the file and copy the exact text.");
        }

        int first = candidates.get(0);
        StringBuilder sb = new StringBuilder();
        sb.append("Edit failed: exact targetText not found, but a whitespace-insensitive match exists");
        if (candidates.size() == 1) {
            sb.append(" at line %d".formatted(first + 1));
        } else {
            sb.append(" at %d locations (lines %s)".formatted(
                    candidates.size(),
                    candidates.stream()
                            .map(line -> String.valueOf(line + 1))
                            .limit(5)
                            .collect(Collectors.joining(", "))));
        }
        sb.append(" in ").append(relPath).append(". The file actually contains:\n");
        int excerptEnd = Math.min(fileLines.size(), first + wantedLines.size() + 1);
        for (int i = first; i < excerptEnd; i++) {
            sb.append("%d: %s%n".formatted(i + 1, fileLines.get(i)));
        }
        sb.append("Retry editFile using the exact text above, preserving whitespace and line breaks.");
        return new EditFileResult(relPath, false, sb.toString());
    }

    @Tool(
            name = "listFiles",
            description =
                    "List files and directories in the workspace tree or a configured allowed root, ignoring .git, target, "
                            + "node_modules, .idea, and anything matched by .gitignore rules. Pass glob to keep only matching "
                            + "paths (for example \"*.java\" or \"src/**\").")
    public ListFilesResult listFiles(
            @ToolParam(
                            required = false,
                            description = "Optional directory path (defaults to workspace root '.', or an absolute or ~/ path within an allowed root)")
                    String directory,
            @ToolParam(required = false, description = "Optional maximum traversal depth (defaults to 4)")
                    Integer maxDepth,
            @ToolParam(
                            required = false,
                            description = "Optional glob filter applied to each listed path, e.g. \"*.java\" or \"src/**\"")
                    String glob) {
        String dirLabel = (directory == null || directory.isBlank()) ? "." : directory;
        int depth = (maxDepth == null || maxDepth <= 0) ? DEFAULT_LIST_DEPTH : maxDepth;
        try {
            Path start = sandbox.resolveSafe(directory, true);

            if (!Files.exists(start)) {
                return new ListFilesResult(dirLabel, depth, 0, List.of(), "Directory not found: " + dirLabel);
            }
            if (!Files.isDirectory(start)) {
                return new ListFilesResult(dirLabel, depth, 0, List.of(), "Path is not a directory: " + dirLabel);
            }

            Pattern globPattern = GlobMatcher.compile(glob);
            // Innermost-first stack of .gitignore matchers; the workspace root's file seeds the
            // stack, nested files are pushed in preVisitDirectory and popped in postVisitDirectory.
            // ArrayDeque iterates head-first, so innermost rules win.
            Deque<GitIgnoreMatcher> ignoreStack = new ArrayDeque<>();
            ignoreStack.push(GitIgnoreMatcher.load(sandbox.root().resolve(".gitignore")));
            List<String> entries = new ArrayList<>();
            int baseDepth = start.getNameCount();

            Files.walkFileTree(start, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(start)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = dir.getFileName().toString();
                    if (IGNORED_DIRS.contains(name)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    int relDepth = dir.getNameCount() - baseDepth;
                    if (relDepth > depth) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (isGitIgnored(ignoreStack, start, dir, true)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    String rel = sandbox.relativize(dir);
                    if (globPattern == null || globPattern.matcher(rel).matches()) {
                        entries.add(rel + "/");
                    }
                    if (relDepth == depth) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    // Pushed only when the subtree is actually visited, so every push is
                    // paired with exactly one postVisitDirectory pop.
                    ignoreStack.push(GitIgnoreMatcher.load(dir.resolve(".gitignore")));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    if (!dir.equals(start) && !ignoreStack.isEmpty()) {
                        ignoreStack.poll();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    int relDepth = file.getNameCount() - baseDepth;
                    if (relDepth > depth) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (isGitIgnored(ignoreStack, start, file, false)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String rel = sandbox.relativize(file);
                    if (globPattern == null || globPattern.matcher(rel).matches()) {
                        entries.add(rel);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });

            Collections.sort(entries);
            return new ListFilesResult(sandbox.relativize(start), depth, entries.size(), entries, null);
        } catch (SecurityException | IllegalArgumentException ex) {
            return new ListFilesResult(dirLabel, depth, 0, List.of(), ex.getMessage());
        } catch (IOException ex) {
            return new ListFilesResult(dirLabel, depth, 0, List.of(), "Failed to list files: " + ex.getMessage());
        }
    }

    @Tool(
            name = "searchText",
            description =
                    "Search files in the workspace or a configured allowed root for a regex or literal text query and return matching 'file:line: content' lines "
                            + "(capped at 100 matches). Ignores .git, target, node_modules, .idea, and anything matched by "
                            + ".gitignore rules. Pass glob to limit which files are searched (for example \"*.java\").")
    public SearchTextResult searchText(
            @ToolParam(description = "Regular expression or literal text to search for") String query,
            @ToolParam(
                            required = false,
                            description = "Optional directory to search within (defaults to '.', or an absolute or ~/ path within an allowed root)")
                    String directory,
            @ToolParam(
                            required = false,
                            description = "Optional glob filter limiting which files are searched, e.g. \"*.java\" or \"src/**\"")
                    String glob) {
        String dirLabel = (directory == null || directory.isBlank()) ? "." : directory;
        if (query == null || query.isEmpty()) {
            return new SearchTextResult("", dirLabel, 0, false, List.of(), "Search query must not be empty.");
        }

        try {
            Path start = sandbox.resolveSafe(directory, true);

            if (!Files.exists(start)) {
                return new SearchTextResult(query, dirLabel, 0, false, List.of(), "Path not found: " + dirLabel);
            }

            Pattern pattern = compileSearchPattern(query);
            Pattern globPattern = GlobMatcher.compile(glob);
            int maxMatches = properties.maxSearchMatches();
            List<String> matches = new ArrayList<>();
            boolean[] truncated = {false};
            Deque<GitIgnoreMatcher> ignoreStack = new ArrayDeque<>();
            ignoreStack.push(GitIgnoreMatcher.load(sandbox.root().resolve(".gitignore")));

            Files.walkFileTree(start, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(start)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (IGNORED_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (isGitIgnored(ignoreStack, start, dir, true)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    ignoreStack.push(GitIgnoreMatcher.load(dir.resolve(".gitignore")));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    if (!dir.equals(start) && !ignoreStack.isEmpty()) {
                        ignoreStack.poll();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (truncated[0]) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile() || attrs.size() > MAX_SEARCH_FILE_BYTES) {
                        return FileVisitResult.CONTINUE;
                    }
                    String relFile = sandbox.relativize(file);
                    if (globPattern != null && !globPattern.matcher(relFile).matches()) {
                        return FileVisitResult.CONTINUE;
                    }
                    try {
                        if (isBinaryFile(file)) {
                            return FileVisitResult.CONTINUE;
                        }
                        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                        for (int i = 0; i < lines.size(); i++) {
                            String line = lines.get(i);
                            Matcher matcher = pattern.matcher(line);
                            if (matcher.find()) {
                                matches.add("%s:%d: %s".formatted(relFile, i + 1, line));
                                if (matches.size() >= maxMatches) {
                                    truncated[0] = true;
                                    return FileVisitResult.TERMINATE;
                                }
                            }
                        }
                    } catch (IOException ignored) {
                        // Skip unreadable or non-UTF-8 files gracefully
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });

            return new SearchTextResult(
                    query, sandbox.relativize(start), matches.size(), truncated[0], matches, null);
        } catch (SecurityException | IllegalArgumentException ex) {
            return new SearchTextResult(query, dirLabel, 0, false, List.of(), ex.getMessage());
        } catch (IOException ex) {
            return new SearchTextResult(query, dirLabel, 0, false, List.of(), "Search failed: " + ex.getMessage());
        }
    }

    @Tool(
            name = "bash",
            description =
                    "Execute a shell command in the workspace root directory. Output streams live to the terminal while the "
                            + "command runs. Returns the exit code and combined stdout/stderr (truncated to 10,000 characters). "
                            + "Defaults to the configured timeout (30 seconds); pass timeoutSeconds to override, capped at 600.")
    public BashResult bash(
            @ToolParam(description = "Shell command to execute") String command,
            @ToolParam(
                            required = false,
                            description = "Optional timeout in seconds for this command (defaults to the configured timeout, capped at 600)")
                    Integer timeoutSeconds) {
        if (command == null || command.isBlank()) {
            return new BashResult("", -1, false, false, "", "Command must not be empty.");
        }

        long effectiveTimeout = (timeoutSeconds == null || timeoutSeconds <= 0)
                ? properties.commandTimeoutSeconds()
                : Math.min(timeoutSeconds, MAX_BASH_TIMEOUT_SECONDS);

        boolean isWindows = System.getProperty("os.name", "")
                .toLowerCase(Locale.ROOT)
                .contains("win");
        ProcessBuilder pb = isWindows
                ? new ProcessBuilder("cmd", "/c", command)
                : new ProcessBuilder("sh", "-c", command);
        pb.directory(sandbox.root().toFile());
        pb.redirectErrorStream(true);

        Process process = null;
        try {
            process = pb.start();
            Process started = process;
            StringBuilder collected = new StringBuilder();
            // Drain stdout/stderr concurrently on a Virtual Thread to avoid pipe deadlocks,
            // emitting each line into the shared sink so the UI can stream progress.
            CompletableFuture<String> outputFuture = CompletableFuture.supplyAsync(
                    () -> readStream(started.getInputStream(), collected),
                    r -> Thread.ofVirtual().name("tau-bash-reader").start(r));

            boolean finished = process.waitFor(effectiveTimeout, TimeUnit.SECONDS);
            boolean timedOut = false;
            int exitCode;
            if (!finished) {
                timedOut = true;
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                exitCode = -1;
            } else {
                exitCode = process.exitValue();
            }

            String rawOutput = outputFuture.get(5, TimeUnit.SECONDS);
            int limit = properties.maxOutputChars();
            boolean truncated = rawOutput.length() > limit;
            String output = truncated
                    ? rawOutput.substring(0, limit)
                            + "\n... [output truncated at %d characters]".formatted(limit)
                    : rawOutput;

            String error = timedOut
                    ? "Command timed out after %d seconds.".formatted(effectiveTimeout)
                    : null;
            return new BashResult(command, exitCode, timedOut, truncated, output, error);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return new BashResult(command, -1, false, false, "", "Command interrupted.");
        } catch (Exception ex) {
            if (process != null) {
                process.destroyForcibly();
            }
            return new BashResult(command, -1, false, false, "", "Failed to execute command: " + ex.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * Returns {@code true} when {@code target} is ignored by the innermost matching
     * {@code .gitignore} rule in {@code stack} (head-first, so innermost files win).
     * The path is tested relative to {@code start}, the traversal root.
     */
    private static boolean isGitIgnored(
            Deque<GitIgnoreMatcher> stack, Path start, Path target, boolean isDirectory) {
        String relative = start.relativize(target).toString().replace(java.io.File.separatorChar, '/');
        for (GitIgnoreMatcher matcher : stack) {
            GitIgnoreMatcher.Verdict verdict = matcher.check(relative, isDirectory);
            if (verdict != GitIgnoreMatcher.Verdict.NO_OPINION) {
                return verdict == GitIgnoreMatcher.Verdict.IGNORE;
            }
        }
        return false;
    }

    private static Pattern compileSearchPattern(String query) {
        try {
            return Pattern.compile(query);
        } catch (PatternSyntaxException ex) {
            return Pattern.compile(query, Pattern.LITERAL);
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static boolean isBinaryFile(Path file) throws IOException {
        byte[] sample = new byte[4096];
        try (InputStream in = Files.newInputStream(file)) {
            int read = in.read(sample);
            for (int i = 0; i < read; i++) {
                if (sample[i] == 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Reads the command's merged output line by line, accumulating it for the tool result while
     * emitting each line into {@link #bashOutputSink} so the active UI can stream progress live.
     */
    private String readStream(InputStream in, StringBuilder collected) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!collected.isEmpty()) {
                    collected.append('\n');
                }
                collected.append(line);
                bashOutputSink.emit(line + "\n");
            }
        } catch (IOException ex) {
            return "Error reading command output: " + ex.getMessage();
        }
        return collected.toString();
    }
}
