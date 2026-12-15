package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tau.tools.WorkspaceSandbox;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PathMentionsTests {

    @TempDir
    Path tempDir;

    private WorkspaceSandbox sandbox;
    private PathMentions mentions;

    @BeforeEach
    void setUp() {
        sandbox = new WorkspaceSandbox(tempDir);
        mentions = new PathMentions(sandbox);
    }

    @Test
    void promptWithoutMentionsIsUnchanged() {
        String prompt = "refactor the agent loop please";
        assertThat(mentions.expand(prompt)).isSameAs(prompt);
    }

    @Test
    void fileMentionIsReplacedWithAttachmentBlock() throws IOException {
        Files.createDirectories(tempDir.resolve("src/main"));
        Files.writeString(tempDir.resolve("src/main/App.java"), "class App {}");

        String expanded = mentions.expand("explain @src/main/App.java briefly");

        assertThat(expanded).contains("<attached-file path=\"src/main/App.java\">");
        assertThat(expanded).contains("class App {}");
        assertThat(expanded).doesNotContain("@src/main/App.java");
        assertThat(expanded).startsWith("explain ").endsWith(" briefly");
    }

    @Test
    void directoryMentionListsEntries() throws IOException {
        Files.createDirectories(tempDir.resolve("src/test"));
        Files.writeString(tempDir.resolve("src/test/FooTests.java"), "x");
        Files.writeString(tempDir.resolve("src/test/BarTests.java"), "y");

        String expanded = mentions.expand("look at @src/test");

        assertThat(expanded).contains("<attached-directory path=\"src/test\">");
        assertThat(expanded).contains("BarTests.java");
        assertThat(expanded).contains("FooTests.java");
    }

    @Test
    void missingMentionIsLeftVerbatim() {
        String prompt = "check @src/nope.java";
        assertThat(mentions.expand(prompt)).isEqualTo(prompt);
    }

    @Test
    void mentionEscapingSandboxIsLeftVerbatim() {
        String prompt = "peek @../outside.txt";
        String expanded = mentions.expand(prompt);
        assertThat(expanded).isEqualTo(prompt);
        assertThat(expanded).doesNotContain("attached");
    }

    @Test
    void binaryFileMentionIsOmittedWithNote() throws IOException {
        Files.write(tempDir.resolve("blob.bin"), new byte[] {(byte) 0x01, 0x02, 0x00, 0x03});

        String expanded = mentions.expand("inspect @blob.bin");

        assertThat(expanded).contains("binary file omitted");
        assertThat(expanded).doesNotContain("\u0000");
    }

    @Test
    void multipleMentionsExpandInOrder() throws IOException {
        Files.writeString(tempDir.resolve("one.txt"), "ONE");
        Files.writeString(tempDir.resolve("two.txt"), "TWO");

        String expanded = mentions.expand("compare @one.txt with @two.txt");

        int one = expanded.indexOf("ONE");
        int two = expanded.indexOf("TWO");
        assertThat(one).isPositive();
        assertThat(two).isGreaterThan(one);
        assertThat(expanded).contains("compare ");
        assertThat(expanded).contains(" with ");
    }
}