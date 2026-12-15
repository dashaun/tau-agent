package dev.tau.cli;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import org.jline.reader.Highlighter;
import org.jline.reader.LineReader;
import org.jline.reader.impl.DefaultParser;
import org.jline.reader.impl.LineReaderImpl;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;

/**
 * JLine 3 {@link LineReader} tailored for Tau's interactive REPL:
 * <ul>
 *   <li>Intercepts bracketed paste events and compacts multi-line pastes into inline
 *       {@code [pasted # lines]} placeholders so line breaks never distort the prompt.</li>
 *   <li>Expands placeholders back to the normalized pasted text upon submission.</li>
 *   <li>Deletes compacted placeholders atomically on Backspace / Delete.</li>
 *   <li>Highlights live paste placeholders and disables shell event/quote expansion.</li>
 * </ul>
 */
final class TauLineReader extends LineReaderImpl {

    private final PasteStore pasteStore;

    TauLineReader(Terminal terminal, Path historyFile) {
        super(terminal, "tau", buildVariables(historyFile));
        this.pasteStore = new PasteStore();
        setHistory(new DefaultHistory());
        setParser(new DefaultParser().escapeChars(null).quoteChars(null));
        setHighlighter(new PastePlaceholderHighlighter(this.pasteStore));
        option(Option.BRACKETED_PASTE, true);
        option(Option.DISABLE_EVENT_EXPANSION, true);
    }

    private static Map<String, Object> buildVariables(Path historyFile) {
        Map<String, Object> vars = new HashMap<>();
        if (historyFile != null) {
            vars.put(LineReader.HISTORY_FILE, historyFile);
        }
        vars.put(LineReader.SECONDARY_PROMPT_PATTERN, "... ");
        return vars;
    }

    @Override
    public boolean beginPaste() {
        String raw = doReadStringUntil(BRACKETED_PASTE_END);
        if (raw == null || raw.isEmpty()) {
            return true;
        }
        PasteStore.CompactionResult result = pasteStore.compact(raw, buf.toString());
        regionActive = RegionType.NONE;
        buf.write(result.displayText());
        return true;
    }

    @Override
    protected boolean backwardDeleteChar() {
        if (count == 1) {
            int placeholderLength = pasteStore.trailingPlaceholderLength(buf.upToCursor());
            if (placeholderLength > 0) {
                buf.backspace(placeholderLength);
                return true;
            }
        }
        return super.backwardDeleteChar();
    }

    @Override
    protected boolean deleteChar() {
        if (count == 1) {
            int placeholderLength = pasteStore.leadingPlaceholderLength(buf.substring(buf.cursor()));
            if (placeholderLength > 0) {
                buf.delete(placeholderLength);
                return true;
            }
        }
        return super.deleteChar();
    }

    String expandPastedText(String line) {
        return pasteStore.expand(line);
    }

    PasteStore pasteStore() {
        return pasteStore;
    }

    static final class PastePlaceholderHighlighter implements Highlighter {

        private static final AttributedStyle PLACEHOLDER_STYLE =
                AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN);

        private final PasteStore pasteStore;

        PastePlaceholderHighlighter(PasteStore pasteStore) {
            this.pasteStore = pasteStore;
        }

        @Override
        public AttributedString highlight(LineReader reader, String buffer) {
            if (buffer == null || buffer.isEmpty()) {
                return AttributedString.EMPTY;
            }
            if (!pasteStore.hasEntries()) {
                return new AttributedString(buffer, TauFullScreenUi.USER_INPUT_STYLE);
            }
            AttributedStringBuilder builder = new AttributedStringBuilder();
            Matcher matcher = PasteStore.PLACEHOLDER_PATTERN.matcher(buffer);
            int lastEnd = 0;
            while (matcher.find()) {
                String token = matcher.group();
                if (pasteStore.containsPlaceholder(token)) {
                    builder.styled(TauFullScreenUi.USER_INPUT_STYLE, buffer.substring(lastEnd, matcher.start()));
                    builder.styled(PLACEHOLDER_STYLE, token);
                    lastEnd = matcher.end();
                }
            }
            builder.styled(TauFullScreenUi.USER_INPUT_STYLE, buffer.substring(lastEnd));
            return builder.toAttributedString();
        }
    }
}
