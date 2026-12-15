package dev.tau.cli;

import dev.tau.tools.WorkspaceSandbox;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Tab completion for {@code @path} mentions: completes file and directory paths under the cursor,
 * resolved against the workspace root and any additional allowed roots. Reuses
 * {@link SlashCommandCompletion.Completion} so both REPL modes apply it with the same cycling
 * logic used for slash commands.
 */
final class PathMentionCompletion {

    private static final int MAX_CANDIDATES = 100;

    private PathMentionCompletion() {}

    /**
     * Finds {@code @path} completion candidates for the word under the cursor.
     *
     * @param buffer the current input text (never contains line breaks in either REPL mode)
     * @param cursor cursor offset within {@code buffer}
     * @param sandbox the active workspace sandbox (null disables completion)
     * @return the completion opportunity, or empty when the word is not an {@code @path} mention
     */
    static Optional<SlashCommandCompletion.Completion> find(
            String buffer, int cursor, WorkspaceSandbox sandbox) {
        if (sandbox == null || buffer == null || buffer.isEmpty() || buffer.indexOf('\n') >= 0) {
            return Optional.empty();
        }
        int position = Math.max(0, Math.min(cursor, buffer.length()));
        int wordStart = position;
        while (wordStart > 0 && !Character.isWhitespace(buffer.charAt(wordStart - 1))) {
            wordStart--;
        }
        int wordEnd = position;
        while (wordEnd < buffer.length() && !Character.isWhitespace(buffer.charAt(wordEnd))) {
            wordEnd++;
        }
        String word = buffer.substring(wordStart, wordEnd);
        if (!word.startsWith("@") || word.length() < 2) {
            return Optional.empty();
        }
        if (PasteStore.PLACEHOLDER_PATTERN.matcher(word).find()) {
            return Optional.empty();
        }
        String typedSource = buffer.substring(wordStart, position);
        if (typedSource.length() < 2) {
            return Optional.empty();
        }
        List<String> candidates = listMatches(sandbox, typedSource.substring(1));
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new SlashCommandCompletion.Completion(candidates, wordStart, wordEnd));
    }

    private static List<String> listMatches(WorkspaceSandbox sandbox, String typed) {
        int slash = typed.lastIndexOf('/');
        String dirPart = slash >= 0 ? typed.substring(0, slash + 1) : "";
        String prefix = slash >= 0 ? typed.substring(slash + 1) : typed;
        String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
        List<String> candidates = new ArrayList<>();
        for (Path root : roots(sandbox)) {
            Path dir = dirPart.isEmpty() ? root : root.resolve(dirPart).normalize();
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> entries = Files.list(dir)) {
                List<Path> sorted = entries
                        .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                        .toList();
                for (Path entry : sorted) {
                    String name = entry.getFileName().toString();
                    if (!name.toLowerCase(Locale.ROOT).startsWith(lowerPrefix)) {
                        continue;
                    }
                    candidates.add("@" + dirPart + name + (Files.isDirectory(entry) ? "/" : ""));
                    if (candidates.size() >= MAX_CANDIDATES) {
                        return candidates;
                    }
                }
            } catch (IOException ignored) {
                // Skip unreadable roots rather than failing the whole completion.
            }
        }
        return candidates;
    }

    private static List<Path> roots(WorkspaceSandbox sandbox) {
        List<Path> roots = new ArrayList<>();
        roots.add(sandbox.root());
        roots.addAll(sandbox.allowedRoots());
        return roots;
    }
}