package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;
import org.jline.reader.impl.LineReaderImpl;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStyle;
import org.junit.jupiter.api.Test;

class TauLineReaderTests {

    private static final String PASTE_START = LineReaderImpl.BRACKETED_PASTE_BEGIN;
    private static final String PASTE_END = LineReaderImpl.BRACKETED_PASTE_END;

    @Test
    void compactsMultiLineBracketedPasteIntoPlaceholderAndExpandsFullPayload() throws IOException {
        String pasted = "line one\r\nline two\r\nline three\r\nline four\r\n";
        String keystrokes = "Explain: " + PASTE_START + pasted + PASTE_END + " please\r";

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Terminal terminal = xtermTerminal(keystrokes, output)) {
            TauLineReader reader = new TauLineReader(terminal, null);
            String line = reader.readLine("tau > ");

            assertThat(line).isEqualTo("Explain: [pasted 4 lines] please");
            assertThat(reader.expandPastedText(line))
                    .isEqualTo("Explain: line one\nline two\nline three\nline four\n please");
            String rendered = output.toString(StandardCharsets.UTF_8);
            assertThat(rendered).contains("[pasted 4 lines]").doesNotContain("line two");
        }
    }

    @Test
    void backspaceDeletesCompactedPlaceholderAtomically() throws IOException {
        String keystrokes = "prefix " + PASTE_START + "one\ntwo\nthree" + PASTE_END + "\u007f" + "replaced\r";

        try (Terminal terminal = xtermTerminal(keystrokes, new ByteArrayOutputStream())) {
            TauLineReader reader = new TauLineReader(terminal, null);
            String line = reader.readLine("tau > ");

            assertThat(line).isEqualTo("prefix replaced");
            assertThat(reader.expandPastedText(line)).isEqualTo("prefix replaced");
        }
    }

    @Test
    void forwardDeleteDeletesCompactedPlaceholderAtomically() throws IOException {
        // Insert placeholder, move cursor to start (Ctrl+A), press Delete (\u001b[3~), submit
        String keystrokes = PASTE_START + "one\ntwo" + PASTE_END + " kept\u0001\u001b[3~\r";

        assertThat(readSingleLine(keystrokes)).isEqualTo(" kept");
    }

    @Test
    void disablesShellEventAndQuoteExpansionInPrompts() throws IOException {
        assertThat(readSingleLine("What's wrong with !foo and \\bar?\r"))
                .isEqualTo("What's wrong with !foo and \\bar?");
    }

    @Test
    void tabCompletesSlashCommands() throws IOException {
        String line = readSingleLine("/ex\t\r", () -> List.of());

        // JLine appends a trailing space after a unique completion; the REPL trims before dispatch
        assertThat(line).isEqualTo("/exit ");
    }

    @Test
    void tabFillsCommonPrefixForAmbiguousModelNames() throws IOException {
        String line = readSingleLine(
                "/model cl\t\r",
                () -> List.of("claude-sonnet-4-6", "claude-opus-4-1", "ollama-qwen3-32b"));

        assertThat(line).isEqualTo("/model claude-");
    }

    @Test
    void tabCompletesUniqueModelNameAfterSlashModel() throws IOException {
        String line = readSingleLine(
                "/model o\t\r",
                () -> List.of("claude-sonnet-4-6", "claude-opus-4-1", "ollama-qwen3-32b"));

        assertThat(line).isEqualTo("/model ollama-qwen3-32b ");
    }

    @Test
    void tabOnPlainPromptLeavesLineUnchanged() throws IOException {
        String line = readSingleLine("hello\t\r", () -> List.of());

        assertThat(line).isEqualTo("hello");
    }

    @Test
    void highlightsOnlyRegisteredPastePlaceholders() {
        PasteStore store = new PasteStore();
        store.compact("line 1\nline 2", "");
        TauLineReader.PastePlaceholderHighlighter highlighter =
                new TauLineReader.PastePlaceholderHighlighter(store);

        String text = "see [pasted 2 lines] and [pasted 9 lines]";
        AttributedString highlighted = highlighter.highlight(null, text);

        assertThat(highlighted.toString()).isEqualTo(text);
        assertThat(highlighted.styleAt(text.indexOf("[pasted 2 lines]")))
                .isEqualTo(AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN));
        assertThat(highlighted.styleAt(0))
                .isEqualTo(TauFullScreenUi.USER_INPUT_STYLE);
        assertThat(highlighted.styleAt(text.indexOf("[pasted 9 lines]")))
                .isEqualTo(TauFullScreenUi.USER_INPUT_STYLE);
    }

    private static String readSingleLine(String keystrokes) throws IOException {
        return readSingleLine(keystrokes, () -> List.of());
    }

    private static String readSingleLine(String keystrokes, Supplier<List<String>> modelNames) throws IOException {
        try (Terminal terminal = xtermTerminal(keystrokes, new ByteArrayOutputStream())) {
            TauLineReader reader = new TauLineReader(terminal, null);
            reader.setCompleter(new SlashCommandCompleter(modelNames));
            return reader.readLine("tau > ");
        }
    }

    private static Terminal xtermTerminal(String input, ByteArrayOutputStream output) throws IOException {
        Terminal terminal = new DumbTerminal(
                "tau-test",
                "xterm-256color",
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                output,
                StandardCharsets.UTF_8);
        terminal.setSize(new Size(120, 40));
        return terminal;
    }
}
