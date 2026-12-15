package dev.tau.agent;

import dev.tau.tools.UnifiedDiff;
import dev.tau.tools.WorkspaceSandbox;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds a short human-readable preview of what a mutating file tool is about to do, shown to
 * the user right before the approval prompt. Never throws: any parsing, sandbox, or I/O failure
 * yields {@code null} so the approval flow simply proceeds without a preview.
 */
public final class ChangePreview {

    private static final int MAX_FILE_CHARS = 400_000;
    private static final int MAX_DIFF_LINES = 1500;

    private ChangePreview() {}

    /**
     * Returns a preview string for {@code editFile} or {@code writeFile}, or {@code null} when
     * no preview applies (other tools, unreadable state, ambiguous matches, oversized files).
     */
    public static String build(WorkspaceSandbox sandbox, String toolName, String rawArgs, JsonMapper mapper) {
        if (sandbox == null || mapper == null || rawArgs == null || rawArgs.isBlank()) {
            return null;
        }
        try {
            JsonNode args = mapper.readTree(rawArgs);
            return switch (toolName) {
                case "editFile" -> editPreview(sandbox, args);
                case "writeFile" -> writePreview(sandbox, args);
                default -> null;
            };
        } catch (Exception ex) {
            return null;
        }
    }

    private static String editPreview(WorkspaceSandbox sandbox, JsonNode args) throws Exception {
        String pathArg = args.path("path").asString("");
        String targetText = args.path("targetText").asString("");
        String replacementText = args.path("replacementText").asString("");
        if (pathArg.isBlank() || targetText.isEmpty()) {
            return null;
        }
        Path target = sandbox.resolveSafe(pathArg);
        if (!Files.isRegularFile(target)) {
            return null;
        }
        String oldContent = readCapped(target);
        if (oldContent == null) {
            long size = Files.size(target);
            return "File %s is too large for a diff preview (%d bytes).".formatted(pathArg, size);
        }
        int matches = countOccurrences(oldContent, targetText);
        if (matches == 0) {
            return null;
        }
        if (matches > 1) {
            return "Target text matches %d locations in %s; editFile requires a unique match."
                    .formatted(matches, pathArg);
        }
        int start = oldContent.indexOf(targetText);
        String newContent = oldContent.substring(0, start) + replacementText + oldContent.substring(start + targetText.length());
        return diffOrSizeNote(sandbox, target, pathArg, oldContent, newContent);
    }

    private static String writePreview(WorkspaceSandbox sandbox, JsonNode args) throws Exception {
        String pathArg = args.path("path").asString("");
        String content = args.path("content").asString("");
        if (pathArg.isBlank()) {
            return null;
        }
        Path target = sandbox.resolveSafe(pathArg);
        String label = sandbox.isWithinWorkspace(target) ? sandbox.relativize(target) : target.toString();
        if (!Files.exists(target)) {
            long lines = content.isEmpty() ? 0 : content.lines().count();
            return "(new file %s: %d bytes, %d line%s)".formatted(
                    label, content.getBytes(StandardCharsets.UTF_8).length, lines, lines == 1 ? "" : "s");
        }
        if (!Files.isRegularFile(target)) {
            return null;
        }
        String oldContent = readCapped(target);
        if (oldContent == null) {
            return "File %s is too large for a diff preview (%d bytes).".formatted(pathArg, Files.size(target));
        }
        return diffOrSizeNote(sandbox, target, pathArg, oldContent, content);
    }

    private static String diffOrSizeNote(
            WorkspaceSandbox sandbox, Path target, String pathArg, String oldContent, String newContent) {
        if (oldContent.equals(newContent)) {
            return "(no change: %s already has the requested content)".formatted(pathArg);
        }
        long oldLines = oldContent.isEmpty() ? 0 : oldContent.lines().count();
        long newLines = newContent.isEmpty() ? 0 : newContent.lines().count();
        if (oldLines + newLines > 2L * MAX_DIFF_LINES) {
            return "Change to %s is too large for a diff preview (%d -> %d lines).".formatted(
                    pathArg, oldLines, newLines);
        }
        String label = sandbox.isWithinWorkspace(target) ? sandbox.relativize(target) : target.toString();
        String diff = UnifiedDiff.unifiedDiff("a/" + label, "b/" + label, oldContent, newContent);
        return diff.isBlank() ? null : diff;
    }

    private static String readCapped(Path file) throws Exception {
        if (Files.size(file) > MAX_FILE_CHARS) {
            return null;
        }
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static int countOccurrences(String haystack, String needle) {
        if (needle.isEmpty()) {
            return 0;
        }
        int count = 0;
        int idx = haystack.indexOf(needle);
        while (idx >= 0) {
            count++;
            idx = haystack.indexOf(needle, idx + needle.length());
        }
        return count;
    }
}