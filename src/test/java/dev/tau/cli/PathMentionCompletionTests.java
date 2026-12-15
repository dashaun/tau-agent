package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tau.tools.WorkspaceSandbox;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PathMentionCompletionTests {

    @TempDir
    Path tempDir;

    private WorkspaceSandbox sandbox;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(tempDir.resolve("src/main"));
        Files.writeString(tempDir.resolve("src/main/App.java"), "class App {}");
        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        sandbox = new WorkspaceSandbox(tempDir);
    }

    private Optional<SlashCommandCompletion.Completion> find(String buffer, int cursor) {
        return PathMentionCompletion.find(buffer, cursor, sandbox);
    }

    @Test
    void completesTopLevelFilesAndDirectories() {
        Optional<SlashCommandCompletion.Completion> found = find("@po", 3);
        assertThat(found).isPresent();
        assertThat(found.get().candidates()).containsExactly("@pom.xml");
        assertThat(found.get().wordStart()).isEqualTo(0);
        assertThat(found.get().wordEnd()).isEqualTo(3);
    }

    @Test
    void completesDirectoriesWithTrailingSlash() {
        Optional<SlashCommandCompletion.Completion> found = find("@sr", 3);
        assertThat(found).isPresent();
        assertThat(found.get().candidates()).containsExactly("@src/");
    }

    @Test
    void completesInsideDirectoryPrefix() {
        Optional<SlashCommandCompletion.Completion> found = find("@src/ma", 7);
        assertThat(found).isPresent();
        assertThat(found.get().candidates()).containsExactly("@src/main/");
    }

    @Test
    void completesDeeplyNestedPath() {
        Optional<SlashCommandCompletion.Completion> found = find("@src/main/App", 13);
        assertThat(found).isPresent();
        assertThat(found.get().candidates()).containsExactly("@src/main/App.java");
    }

    @Test
    void midBufferMentionCompletes() {
        String buffer = "explain @src/main/App and ship it";
        int cursor = buffer.indexOf("App") + 3;
        Optional<SlashCommandCompletion.Completion> found = find(buffer, cursor);
        assertThat(found).isPresent();
        assertThat(found.get().candidates()).containsExactly("@src/main/App.java");
    }

    @Test
    void plainWordDoesNotComplete() {
        assertThat(find("explain pom", 11)).isEmpty();
    }

    @Test
    void bareAtSignDoesNotComplete() {
        assertThat(find("@", 1)).isEmpty();
    }

    @Test
    void unknownPrefixYieldsNoCandidates() {
        assertThat(find("@zzz", 4)).isEmpty();
    }

    @Test
    void nullSandboxDisablesCompletion() {
        assertThat(PathMentionCompletion.find("@po", 3, null)).isEmpty();
    }

    @Test
    void slashCommandsDoNotTriggerPathCompletion() {
        assertThat(PathMentionCompletion.find("/mo", 3, sandbox)).isEmpty();
    }
}