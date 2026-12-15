package dev.tau.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class UnifiedDiffTests {

    @Test
    void identicalTextProducesEmptyDiff() {
        String text = "alpha\nbeta\ngamma\n";
        assertThat(UnifiedDiff.unifiedDiff("a/f", "b/f", text, text)).isEmpty();
    }

    @Test
    void singleLineChangeProducesHunk() {
        String diff = UnifiedDiff.unifiedDiff("a/f.txt", "b/f.txt", "alpha\nbeta\ngamma\n", "alpha\nBETA\ngamma\n");
        assertThat(diff).startsWith("--- a/f.txt\n+++ b/f.txt\n");
        assertThat(diff).contains("@@ ");
        assertThat(diff).contains("-beta");
        assertThat(diff).contains("+BETA");
        assertThat(diff).contains(" alpha");
        assertThat(diff).contains(" gamma");
    }

    @Test
    void insertionOnlyDiff() {
        String diff = UnifiedDiff.unifiedDiff("a/f.txt", "b/f.txt", "alpha\n", "alpha\nbeta\n");
        assertThat(diff).contains("+beta");
        // Skip the --- / +++ header lines, which contain '-' by design.
        assertThat(diff.lines().skip(2).filter(line -> line.startsWith("-"))).isEmpty();
    }

    @Test
    void deletionOnlyDiff() {
        String diff = UnifiedDiff.unifiedDiff("a/f.txt", "b/f.txt", "alpha\nbeta\n", "alpha\n");
        assertThat(diff).contains("-beta");
    }

    @Test
    void distantChangesProduceSeparateHunks() {
        StringBuilder oldText = new StringBuilder();
        StringBuilder newText = new StringBuilder();
        for (int i = 1; i <= 30; i++) {
            oldText.append("line").append(i).append('\n');
            newText.append("line").append(i).append('\n');
        }
        String oldStr = oldText.toString();
        String newStr = newText.toString()
                .replace("line1\n", "LINE1\n")
                .replace("line30\n", "LINE30\n");
        String diff = UnifiedDiff.unifiedDiff("a/f.txt", "b/f.txt", oldStr, newStr);
        assertThat(diff.split("@@ ", -1)).hasSize(3); // header + two hunks
        assertThat(diff).contains("-line1").contains("+LINE1");
        assertThat(diff).contains("-line30").contains("+LINE30");
    }

    @Test
    void closeChangesMergeIntoOneHunk() {
        // Changes separated by fewer than 2*context equal lines share one hunk.
        String oldStr = "a\nb\nc\nd\ne\nf\ng\nh\ni\nj\nk\nl\n";
        String newStr = "A\nb\nC\nd\ne\nf\ng\nh\ni\nj\nk\nl\n";
        String diff = UnifiedDiff.unifiedDiff("a/f.txt", "b/f.txt", oldStr, newStr);
        assertThat(diff.split("@@ ", -1)).hasSize(2); // header + one merged hunk
        assertThat(diff).contains("-a").contains("-c").contains("+A").contains("+C");
    }

    @Test
    void emptyOldTextIsPureInsertion() {
        String diff = UnifiedDiff.unifiedDiff("a/new.txt", "b/new.txt", "", "hello\nworld\n");
        assertThat(diff).contains("+hello");
        assertThat(diff).contains("+world");
    }
}