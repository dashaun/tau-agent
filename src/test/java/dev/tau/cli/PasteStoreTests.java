package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tau.cli.PasteStore.CompactionResult;
import org.junit.jupiter.api.Test;

class PasteStoreTests {

    @Test
    void normalizesCrlfCrAndLfLineEndingsWithoutDoublingBreaks() {
        assertThat(PasteStore.normalizeLineEndings("a\r\nb\r\nc\r\n")).isEqualTo("a\nb\nc\n");
        assertThat(PasteStore.normalizeLineEndings("a\rb\rc")).isEqualTo("a\nb\nc");
        assertThat(PasteStore.normalizeLineEndings("a\r\nb\rc\nd")).isEqualTo("a\nb\nc\nd");
        assertThat(PasteStore.normalizeLineEndings("")).isEmpty();
        assertThat(PasteStore.normalizeLineEndings(null)).isEmpty();
    }

    @Test
    void countsLinesAccuratelyAcrossEdgeCases() {
        assertThat(PasteStore.countLines("")).isZero();
        assertThat(PasteStore.countLines("single line")).isEqualTo(1);
        assertThat(PasteStore.countLines("single line\n")).isEqualTo(1);
        assertThat(PasteStore.countLines("a\nb")).isEqualTo(2);
        assertThat(PasteStore.countLines("a\nb\n")).isEqualTo(2);
        assertThat(PasteStore.countLines("a\n\nb")).isEqualTo(3);
        assertThat(PasteStore.countLines("a\n\nb\n")).isEqualTo(3);
        assertThat(PasteStore.countLines("\n\n")).isEqualTo(2);
    }

    @Test
    void singleLineWithoutLineBreakIsInsertedInlineWithoutCompacting() {
        PasteStore store = new PasteStore();

        CompactionResult result = store.compact("src/main/java/dev/tau/cli/TauReplRunner.java", "");

        assertThat(result.compacted()).isFalse();
        assertThat(result.lineCount()).isEqualTo(1);
        assertThat(result.displayText()).isEqualTo("src/main/java/dev/tau/cli/TauReplRunner.java");
        assertThat(store.hasEntries()).isFalse();
    }

    @Test
    void singleLineWithTrailingNewlineCompactsToSingularPlaceholder() {
        PasteStore store = new PasteStore();

        CompactionResult result = store.compact("hello world\r\n", "");

        assertThat(result.compacted()).isTrue();
        assertThat(result.lineCount()).isEqualTo(1);
        assertThat(result.displayText()).isEqualTo("[pasted 1 line]");
        assertThat(store.expand(result.displayText())).isEqualTo("hello world\n");
    }

    @Test
    void multiLinePasteCompactsAndExpandsBackInPlace() {
        PasteStore store = new PasteStore();

        CompactionResult result = store.compact("line 1\r\nline 2\r\nline 3\r\n", "Explain: ");

        assertThat(result.compacted()).isTrue();
        assertThat(result.lineCount()).isEqualTo(3);
        assertThat(result.displayText()).isEqualTo("[pasted 3 lines]");
        assertThat(store.expand("Explain: [pasted 3 lines] please"))
                .isEqualTo("Explain: line 1\nline 2\nline 3\n please");
    }

    @Test
    void multiplePastesWithSameLineCountGetDistinctPlaceholdersAndExpandIndependently() {
        PasteStore store = new PasteStore();

        CompactionResult first = store.compact("a1\na2", "Compare ");
        String bufferAfterFirst = "Compare " + first.displayText() + " with ";
        CompactionResult second = store.compact("b1\nb2", bufferAfterFirst);

        assertThat(first.displayText()).isEqualTo("[pasted 2 lines]");
        assertThat(second.displayText()).isEqualTo("[pasted 2 lines #2]");
        assertThat(store.expand(bufferAfterFirst + second.displayText()))
                .isEqualTo("Compare a1\na2 with b1\nb2");
    }

    @Test
    void expansionIsSinglePassAndHandlesRegexSpecialCharacters() {
        PasteStore store = new PasteStore();

        CompactionResult first = store.compact("literal [pasted 2 lines #2]\nwith $1 and \\\\path", "");
        CompactionResult second = store.compact("other 1\nother 2", first.displayText() + " ");

        String expanded = store.expand(first.displayText() + " | " + second.displayText() + " | [pasted 99 lines]");
        assertThat(expanded)
                .isEqualTo("literal [pasted 2 lines #2]\nwith $1 and \\\\path | other 1\nother 2 | [pasted 99 lines]");
    }

    @Test
    void detectsTrailingAndLeadingPlaceholdersForAtomicDeletion() {
        PasteStore store = new PasteStore();
        CompactionResult result = store.compact("one\ntwo\nthree", "");
        String token = result.displayText();

        assertThat(store.trailingPlaceholderLength("check " + token)).isEqualTo(token.length());
        assertThat(store.trailingPlaceholderLength("check " + token + " ")).isZero();
        assertThat(store.trailingPlaceholderLength("check [pasted 99 lines]")).isZero();

        assertThat(store.leadingPlaceholderLength(token + " after")).isEqualTo(token.length());
        assertThat(store.leadingPlaceholderLength(" " + token)).isZero();
        assertThat(store.leadingPlaceholderLength("[pasted 99 lines] after")).isZero();
    }

    @Test
    void respectsBoundedCapacity() {
        PasteStore store = new PasteStore(2);

        store.compact("a\nb", "");
        store.compact("a\nb\nc", "");
        store.compact("a\nb\nc\nd", "");

        assertThat(store.containsPlaceholder("[pasted 2 lines]")).isFalse();
        assertThat(store.containsPlaceholder("[pasted 3 lines]")).isTrue();
        assertThat(store.containsPlaceholder("[pasted 4 lines]")).isTrue();
    }
}
