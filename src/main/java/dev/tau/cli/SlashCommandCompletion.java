package dev.tau.cli;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Shared slash-command completion logic for Tau's interactive input line, used by both the
 * classic JLine REPL (via {@link SlashCommandCompleter}) and the full-screen TUI.
 *
 * <p>Completion is only offered while the input starts with {@code /}:
 * <ul>
 *   <li>On the first word it completes slash commands ({@code /model}, {@code /clear}, ...).</li>
 *   <li>On the second word after {@code /model} it completes switchable model names and the
 *       {@code refresh} sub-command.</li>
 * </ul>
 */
final class SlashCommandCompletion {

    static final List<String> SLASH_COMMANDS = List.of(
            "/help",
            "/tools",
            "/sessions",
            "/resume",
            "/compact",
            "/clear",
            "/agents",
            "/model",
            "/approval",
            "/exit",
            "/quit",
            "/continue");

    private SlashCommandCompletion() {}

    /**
     * A completion opportunity: the candidate names plus the range {@code [wordStart, wordEnd)}
     * of the whole word under the cursor that a completion should replace.
     */
    record Completion(List<String> candidates, int wordStart, int wordEnd) {}

    /**
     * Finds completion candidates for the word under the cursor in the given input buffer.
     *
     * @param buffer the current input text (never contains line breaks in either REPL mode)
     * @param cursor cursor offset within {@code buffer}
     * @param modelNames supplier of every switchable model name (may be null)
     * @return the completion opportunity, or empty when no completion applies (caller should
     *     keep its default key behavior)
     */
    static Optional<Completion> find(String buffer, int cursor, Supplier<List<String>> modelNames) {
        if (buffer == null || buffer.isEmpty() || buffer.indexOf('\n') >= 0) {
            return Optional.empty();
        }
        int position = Math.max(0, Math.min(cursor, buffer.length()));
        if (buffer.charAt(0) != '/') {
            return Optional.empty();
        }

        int wordStart = position;
        while (wordStart > 0 && !Character.isWhitespace(buffer.charAt(wordStart - 1))) {
            wordStart--;
        }
        int wordEnd = position;
        while (wordEnd < buffer.length() && !Character.isWhitespace(buffer.charAt(wordEnd))) {
            wordEnd++;
        }
        String word = buffer.substring(wordStart, wordEnd);
        if (PasteStore.PLACEHOLDER_PATTERN.matcher(word).find()) {
            return Optional.empty();
        }

        String typed = buffer.substring(wordStart, position);
        List<String> pool =
                wordStart == 0 ? SLASH_COMMANDS : modelArgumentPool(buffer, wordStart, modelNames);
        if (pool.isEmpty()) {
            return Optional.empty();
        }
        String lowerTyped = typed.toLowerCase(Locale.ROOT);
        List<String> candidates =
                pool.stream()
                        .filter(candidate -> candidate.toLowerCase(Locale.ROOT).startsWith(lowerTyped))
                        .toList();
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Completion(candidates, wordStart, wordEnd));
    }

    /**
     * The completion pool for the second word: only after {@code /model} do we offer switchable
     * model names plus the {@code refresh} sub-command.
     */
    private static List<String> modelArgumentPool(
            String buffer, int wordStart, Supplier<List<String>> modelNames) {
        String[] previousWords = buffer.substring(0, wordStart).trim().split("\\s+");
        if (previousWords.length != 1 || !"/model".equalsIgnoreCase(previousWords[0])) {
            return List.of();
        }
        List<String> pool = new ArrayList<>(16);
        if (modelNames != null) {
            for (String name : modelNames.get()) {
                if (name != null && !name.isBlank() && !pool.contains(name)) {
                    pool.add(name.trim());
                }
            }
        }
        pool.add("refresh");
        return pool;
    }
}
