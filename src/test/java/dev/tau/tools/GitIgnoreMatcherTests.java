package dev.tau.tools;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitIgnoreMatcherTests {

    @TempDir
    Path tempDir;

    private GitIgnoreMatcher load(String content) throws IOException {
        Path file = tempDir.resolve(".gitignore");
        Files.writeString(file, content);
        return GitIgnoreMatcher.load(file);
    }

    @Test
    void loadMissingFileYieldsEmptyMatcher() {
        GitIgnoreMatcher matcher = GitIgnoreMatcher.load(tempDir.resolve("missing"));
        assertThat(matcher.isEmpty()).isTrue();
        assertThat(matcher.check("anything.txt", false)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
        assertThat(matcher.isIgnored("anything.txt", false)).isFalse();
    }

    @Test
    void directoryOnlyRuleSkipsRegularFiles() throws IOException {
        GitIgnoreMatcher matcher = load("target/\n");
        assertThat(matcher.check("target", true)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("module/target", true)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("target", false)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
    }

    @Test
    void unanchoredPatternsMatchAtAnyDepth() throws IOException {
        GitIgnoreMatcher matcher = load("# comment\n\n*.log\n");
        assertThat(matcher.check("app.log", false)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("logs/deep/app.log", false)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("src/main/App.java", false)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
    }

    @Test
    void leadingSlashAnchorsToRoot() throws IOException {
        GitIgnoreMatcher matcher = load("/build\n");
        assertThat(matcher.check("build", true)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("sub/build", true)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
    }

    @Test
    void interiorSlashAnchorsPattern() throws IOException {
        GitIgnoreMatcher matcher = load("docs/tmp/\n");
        assertThat(matcher.check("docs/tmp", true)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("src/docs/tmp", true)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
    }

    @Test
    void negationReinstatesIgnoredPaths() throws IOException {
        GitIgnoreMatcher matcher = load("*.log\n!keep.log\n");
        assertThat(matcher.check("app.log", false)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("keep.log", false)).isEqualTo(GitIgnoreMatcher.Verdict.ALLOW);
    }

    @Test
    void doubleStarCrossesDirectories() throws IOException {
        GitIgnoreMatcher matcher = load("logs/**/*.tmp\n");
        assertThat(matcher.check("logs/a.tmp", false)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("logs/deep/nested/b.tmp", false))
                .isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("src/a.tmp", false)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
    }

    @Test
    void questionMarkMatchesSingleCharacter() throws IOException {
        GitIgnoreMatcher matcher = load("report?.txt\n");
        assertThat(matcher.check("report1.txt", false)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
        assertThat(matcher.check("report12.txt", false)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
    }

    @Test
    void blankAndRootPathsHaveNoOpinion() throws IOException {
        GitIgnoreMatcher matcher = load("*\n");
        assertThat(matcher.check(null, false)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
        assertThat(matcher.check("", false)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
        assertThat(matcher.check(".", false)).isEqualTo(GitIgnoreMatcher.Verdict.NO_OPINION);
        assertThat(matcher.check("anything", false)).isEqualTo(GitIgnoreMatcher.Verdict.IGNORE);
    }
}