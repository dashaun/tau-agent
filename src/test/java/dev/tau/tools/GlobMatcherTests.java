package dev.tau.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class GlobMatcherTests {

    @Test
    void blankGlobMatchesEverything() {
        assertThat(GlobMatcher.matches(null, "src/App.java")).isTrue();
        assertThat(GlobMatcher.matches("   ", "anything")).isTrue();
    }

    @Test
    void starSpansPathSeparators() {
        assertThat(GlobMatcher.matches("*.java", "src/main/java/Foo.java")).isTrue();
        assertThat(GlobMatcher.matches("*.java", "Foo.java")).isTrue();
        assertThat(GlobMatcher.matches("*.java", "notes/readme.md")).isFalse();
    }

    @Test
    void prefixGlobFiltersByExtension() {
        assertThat(GlobMatcher.matches("src/**", "src/main/App.java")).isTrue();
        assertThat(GlobMatcher.matches("src/**", "test/App.java")).isFalse();
    }

    @Test
    void questionMarkMatchesSingleNonSlashCharacter() {
        assertThat(GlobMatcher.matches("report?.txt", "report1.txt")).isTrue();
        assertThat(GlobMatcher.matches("report?.txt", "report12.txt")).isFalse();
        assertThat(GlobMatcher.matches("re?ort.txt", "reXort.txt")).isTrue();
        assertThat(GlobMatcher.matches("re?ort.txt", "reXrort.txt")).isFalse();
    }

    @Test
    void leadingDotSlashIsNormalizedAway() {
        assertThat(GlobMatcher.matches("*.md", "./notes/readme.md")).isTrue();
    }

    @Test
    void nullPathNeverMatches() {
        assertThat(GlobMatcher.matches("*.java", null)).isFalse();
    }
}