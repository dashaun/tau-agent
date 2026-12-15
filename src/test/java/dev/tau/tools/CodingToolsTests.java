package dev.tau.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tau.config.TauProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CodingToolsTests {

    @TempDir
    Path tempDir;

    private WorkspaceSandbox sandbox;
    private CodingTools tools;

    @BeforeEach
    void setUp() {
        TauProperties properties = new TauProperties(
                "claude-sonnet-4-6",
                tempDir.toString(),
                25,
                5,
                10_000,
                500,
                100);
        this.sandbox = new WorkspaceSandbox(tempDir);
        this.tools = new CodingTools(sandbox, properties);
    }

    @Test
    void writeAndReadFileWithLineNumbers() {
        CodingTools.WriteFileResult written = tools.writeFile(
                "src/example/Hello.java",
                "line1\nline2\nline3\nline4\n");

        assertThat(written.success()).isTrue();
        assertThat(written.createdParentDirs()).isTrue();
        assertThat(written.path()).isEqualTo("src/example/Hello.java");

        CodingTools.ReadFileResult read = tools.readFile("src/example/Hello.java", 2, 3);
        assertThat(read.error()).isNull();
        assertThat(read.startLine()).isEqualTo(2);
        assertThat(read.endLine()).isEqualTo(3);
        assertThat(read.totalLines()).isEqualTo(4);
        assertThat(read.content()).contains("2: line2").contains("3: line3");
        assertThat(read.content()).doesNotContain("line1").doesNotContain("line4");
    }

    @Test
    void readFileCapsDefaultWindowAt500Lines() throws IOException {
        String bigFile = IntStream.rangeClosed(1, 600)
                .mapToObj(i -> "content-" + i)
                .collect(Collectors.joining("\n"));
        Files.writeString(tempDir.resolve("big.txt"), bigFile);

        CodingTools.ReadFileResult read = tools.readFile("big.txt", null, null);
        assertThat(read.error()).isNull();
        assertThat(read.startLine()).isEqualTo(1);
        assertThat(read.endLine()).isEqualTo(500);
        assertThat(read.totalLines()).isEqualTo(600);
        assertThat(read.truncated()).isTrue();
    }

    @Test
    void editFileHandlesUniqueMissingAndDuplicateTargets() throws IOException {
        Files.writeString(tempDir.resolve("sample.txt"), "alpha\nbeta\ngamma\nbeta\n");

        CodingTools.EditFileResult missing = tools.editFile("sample.txt", "delta", "DELTA");
        assertThat(missing.success()).isFalse();
        assertThat(missing.message()).contains("not found");

        CodingTools.EditFileResult duplicate = tools.editFile("sample.txt", "beta", "BETA");
        assertThat(duplicate.success()).isFalse();
        assertThat(duplicate.message()).contains("matched 2 times");

        CodingTools.EditFileResult unique = tools.editFile("sample.txt", "gamma", "GAMMA");
        assertThat(unique.success()).isTrue();
        assertThat(Files.readString(tempDir.resolve("sample.txt"))).contains("GAMMA");
    }

    @Test
    void listFilesIgnoresBuildAndVcsDirectories() throws IOException {
        Files.createDirectories(tempDir.resolve(".git/objects"));
        Files.writeString(tempDir.resolve(".git/HEAD"), "ref: refs/heads/main");
        Files.createDirectories(tempDir.resolve("target/classes"));
        Files.writeString(tempDir.resolve("target/classes/App.class"), "x");
        Files.createDirectories(tempDir.resolve("node_modules/pkg"));
        Files.writeString(tempDir.resolve("node_modules/pkg/index.js"), "x");
        Files.createDirectories(tempDir.resolve(".idea"));
        Files.writeString(tempDir.resolve(".idea/workspace.xml"), "x");
        Files.createDirectories(tempDir.resolve("src/main"));
        Files.writeString(tempDir.resolve("src/main/App.java"), "class App {}");
        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");

        CodingTools.ListFilesResult result = tools.listFiles(null, 4, null);
        assertThat(result.error()).isNull();
        assertThat(result.entries()).contains("pom.xml", "src/", "src/main/", "src/main/App.java");
        assertThat(result.entries())
                .noneMatch(e -> e.startsWith(".git")
                        || e.startsWith("target")
                        || e.startsWith("node_modules")
                        || e.startsWith(".idea"));
    }

    @Test
    void searchTextFindsMatchesAndRespectsCap() throws IOException {
        String manyMatches = IntStream.rangeClosed(1, 120)
                .mapToObj(i -> "needle line " + i)
                .collect(Collectors.joining("\n"));
        Files.writeString(tempDir.resolve("haystack.txt"), manyMatches);

        CodingTools.SearchTextResult result = tools.searchText("needle\\s+line", ".", null);
        assertThat(result.error()).isNull();
        assertThat(result.matchCount()).isEqualTo(100);
        assertThat(result.truncated()).isTrue();
        assertThat(result.matches().getFirst()).startsWith("haystack.txt:1: needle line 1");
    }

    @Test
    void bashExecutesCommandInWorkspace() {
        CodingTools.BashResult result = tools.bash("echo hello-tau", null);
        assertThat(result.error()).isNull();
        assertThat(result.exitCode()).isEqualTo(0);
        assertThat(result.timedOut()).isFalse();
        assertThat(result.output()).contains("hello-tau");
    }

    @Test
    void rejectsPathTraversalOutsideWorkspace() {
        assertThatThrownBy(() -> sandbox.resolveSafe("../outside.txt"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("escapes workspace root");

        CodingTools.ReadFileResult readResult = tools.readFile("../../etc/passwd", null, null);
        assertThat(readResult.error()).contains("Access denied");

        CodingTools.WriteFileResult writeResult = tools.writeFile("../escape.txt", "nope");
        assertThat(writeResult.success()).isFalse();
        assertThat(writeResult.message()).contains("Access denied");
    }
}
