package dev.tau.cli;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compacts multi-line pasted text into short inline placeholders such as
 * {@code [pasted 12 lines]} while retaining the normalized full payload for expansion
 * when the prompt is submitted.
 */
final class PasteStore {

    static final Pattern PLACEHOLDER_PATTERN =
            Pattern.compile("\\[pasted \\d+ lines?(?: #\\d+)?\\]");

    private static final int DEFAULT_MAX_ENTRIES = 128;

    private final Map<String, String> entries;

    record CompactionResult(String displayText, boolean compacted, int lineCount) {}

    PasteStore() {
        this(DEFAULT_MAX_ENTRIES);
    }

    PasteStore(int maxEntries) {
        int capacity = Math.max(1, maxEntries);
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > capacity;
            }
        };
    }

    static String normalizeLineEndings(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    static int countLines(String normalizedText) {
        if (normalizedText == null || normalizedText.isEmpty()) {
            return 0;
        }
        return (int) normalizedText.lines().count();
    }

    static boolean shouldCompact(String normalizedText) {
        return normalizedText != null && normalizedText.indexOf('\n') >= 0;
    }

    static String formatPlaceholder(int lineCount, int duplicateIndex) {
        String unit = lineCount == 1 ? "line" : "lines";
        if (duplicateIndex <= 1) {
            return "[pasted " + lineCount + " " + unit + "]";
        }
        return "[pasted " + lineCount + " " + unit + " #" + duplicateIndex + "]";
    }

    CompactionResult compact(String rawText, String currentBuffer) {
        String normalized = normalizeLineEndings(rawText);
        if (normalized.isEmpty()) {
            return new CompactionResult("", false, 0);
        }
        if (!shouldCompact(normalized)) {
            return new CompactionResult(normalized, false, 1);
        }

        int lineCount = countLines(normalized);
        String buffer = currentBuffer != null ? currentBuffer : "";
        int duplicateIndex = 1;
        String placeholder = formatPlaceholder(lineCount, duplicateIndex);
        while (buffer.contains(placeholder)) {
            duplicateIndex++;
            placeholder = formatPlaceholder(lineCount, duplicateIndex);
        }
        entries.put(placeholder, normalized);
        return new CompactionResult(placeholder, true, lineCount);
    }

    String expand(String input) {
        if (input == null || input.isEmpty() || entries.isEmpty()) {
            return input;
        }
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(input);
        StringBuilder expanded = new StringBuilder(input.length());
        while (matcher.find()) {
            String token = matcher.group();
            String payload = entries.get(token);
            String replacement = payload != null ? payload : token;
            matcher.appendReplacement(expanded, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(expanded);
        return expanded.toString();
    }

    boolean containsPlaceholder(String token) {
        return token != null && entries.containsKey(token);
    }

    boolean hasEntries() {
        return !entries.isEmpty();
    }

    int trailingPlaceholderLength(String textBeforeCursor) {
        if (textBeforeCursor == null || !textBeforeCursor.endsWith("]") || entries.isEmpty()) {
            return 0;
        }
        int openIndex = textBeforeCursor.lastIndexOf('[');
        if (openIndex < 0) {
            return 0;
        }
        String candidate = textBeforeCursor.substring(openIndex);
        return entries.containsKey(candidate) ? candidate.length() : 0;
    }

    int leadingPlaceholderLength(String textFromCursor) {
        if (textFromCursor == null || !textFromCursor.startsWith("[pasted ") || entries.isEmpty()) {
            return 0;
        }
        int closeIndex = textFromCursor.indexOf(']');
        if (closeIndex < 0) {
            return 0;
        }
        String candidate = textFromCursor.substring(0, closeIndex + 1);
        return entries.containsKey(candidate) ? candidate.length() : 0;
    }
}
