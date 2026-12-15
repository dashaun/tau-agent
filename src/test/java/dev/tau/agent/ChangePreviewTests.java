package dev.tau.agent;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tau.tools.WorkspaceSandbox;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ChangePreviewTests {

    @TempDir
    Path tempDir;

    private WorkspaceSandbox sandbox;
    private final JsonMapper mapper = JsonMapper.builder().build();

    @BeforeEach
    void setUp() {
        sandbox = new WorkspaceSandbox(tempDir);
    }

    @Test
    void writeFileOfNewFileSummarizesSizeAndLines() {
        String args = """
                {"path": "notes/new.md", "content": "one\\ntwo\\nthree\\n"}
                """;
        String preview = ChangePreview.build(sandbox, "writeFile", args, mapper);
        assertThat(preview).isNotNull();
        assertThat(preview).startsWith("(new file notes/new.md:");
        assertThat(preview).contains("3 lines");
    }

    @Test
    void writeFileOverExistingFileProducesDiff() throws IOException {
        Files.writeString(tempDir.resolve("app.txt"), "alpha\nbeta\n");
        String args = """
                {"path": "app.txt", "content": "alpha\\nBETA\\n"}
                """;
        String preview = ChangePreview.build(sandbox, "writeFile", args, mapper);
        assertThat(preview).contains("-beta").contains("+BETA").contains("@@ ");
    }

    @Test
    void editFileWithUniqueMatchProducesDiff() throws IOException {
        Files.writeString(tempDir.resolve("app.txt"), "alpha\nbeta\ngamma\n");
        String args = """
                {"path": "app.txt", "targetText": "beta", "replacementText": "BETA"}
                """;
        String preview = ChangePreview.build(sandbox, "editFile", args, mapper);
        assertThat(preview).contains("-beta").contains("+BETA");
    }

    @Test
    void editFileWithAmbiguousMatchExplainsFailure() throws IOException {
        Files.writeString(tempDir.resolve("app.txt"), "dup\ndup\n");
        String args = """
                {"path": "app.txt", "targetText": "dup", "replacementText": "x"}
                """;
        String preview = ChangePreview.build(sandbox, "editFile", args, mapper);
        assertThat(preview).contains("matches 2 locations");
    }

    @Test
    void editFileWithNoMatchYieldsNoPreview() throws IOException {
        Files.writeString(tempDir.resolve("app.txt"), "alpha\n");
        String args = """
                {"path": "app.txt", "targetText": "missing", "replacementText": "x"}
                """;
        assertThat(ChangePreview.build(sandbox, "editFile", args, mapper)).isNull();
    }

    @Test
    void otherToolsAndBadInputYieldNoPreview() {
        assertThat(ChangePreview.build(sandbox, "bash", "{\"command\": \"ls\"}", mapper)).isNull();
        assertThat(ChangePreview.build(sandbox, "editFile", "not json", mapper)).isNull();
        assertThat(ChangePreview.build(null, "editFile", "{}", mapper)).isNull();
        assertThat(ChangePreview.build(sandbox, "editFile", null, mapper)).isNull();
    }
}