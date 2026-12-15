package dev.tau.cli;

import dev.tau.tools.WorkspaceSandbox;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.LineReader;
import org.jline.reader.ParsedLine;

/**
 * JLine {@link Completer} for the classic Tau REPL: Tab completes slash commands on the first
 * word and, after {@code /model}, the names of every switchable model plus {@code refresh}.
 * When the word under the cursor is an {@code @path} mention, Tab completes workspace file and
 * directory paths instead.
 */
final class SlashCommandCompleter implements Completer {

    private final Supplier<List<String>> modelNames;
    private final WorkspaceSandbox sandbox;

    SlashCommandCompleter(Supplier<List<String>> modelNames) {
        this(modelNames, null);
    }

    SlashCommandCompleter(Supplier<List<String>> modelNames, WorkspaceSandbox sandbox) {
        this.modelNames = Objects.requireNonNull(modelNames, "modelNames");
        this.sandbox = sandbox;
    }

    @Override
    public void complete(LineReader reader, ParsedLine line, List<Candidate> candidates) {
        SlashCommandCompletion.find(line.line(), line.cursor(), modelNames)
                .or(() -> PathMentionCompletion.find(line.line(), line.cursor(), sandbox))
                .ifPresent(
                        completion ->
                                completion.candidates().forEach(name -> candidates.add(new Candidate(name))));
    }
}
