package dev.tau.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tau.config.TauProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class WorkspaceSandboxTests {

    @TempDir
    Path tempDir;

    @Test
    void allowsReadWriteEditListAndSearchInConfiguredAllowedRoot() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("workspace"));
        Path sharedNotes = Files.createDirectories(tempDir.resolve("Shared Notes/Public"));
        Path notesDir = Files.createDirectories(sharedNotes.resolve("Notes"));
        Files.writeString(sharedNotes.resolve("index.md"), "- [[sample]]: sample note\n");
        Files.writeString(notesDir.resolve("sample.md"), "alpha\nbeta\n");

        TauProperties properties = props(workspace, sharedNotes.toString());
        WorkspaceSandbox sandbox = new WorkspaceSandbox(
                properties.resolvedWorkspacePath(), properties.resolvedAllowedRootPaths());
        CodingTools tools = new CodingTools(sandbox, properties);

        assertThat(sandbox.allowedRoots()).hasSize(1);
        assertThat(sandbox.isWithinWorkspace(sandbox.resolveSafe("local.txt"))).isTrue();
        assertThat(sandbox.isWithinWorkspace(sandbox.resolveSafe(sharedNotes.resolve("index.md").toString())))
                .isFalse();

        CodingTools.ReadFileResult read = tools.readFile(sharedNotes.resolve("index.md").toString(), null, null);
        assertThat(read.error()).isNull();
        assertThat(read.content()).contains("[[sample]]");

        Path newNote = notesDir.resolve("new-note.md");
        assertThat(tools.writeFile(newNote.toString(), "durable fact\n").success()).isTrue();
        assertThat(Files.readString(newNote)).isEqualTo("durable fact\n");

        assertThat(tools.editFile(notesDir.resolve("sample.md").toString(), "beta", "BETA").success()).isTrue();
        assertThat(Files.readString(notesDir.resolve("sample.md"))).isEqualTo("alpha\nBETA\n");

        CodingTools.ListFilesResult listed = tools.listFiles(sharedNotes.toString(), 4, null);
        assertThat(listed.error()).isNull();
        assertThat(listed.entries())
                .anyMatch(e -> e.endsWith("index.md"))
                .anyMatch(e -> e.endsWith("Notes/sample.md"))
                .anyMatch(e -> e.endsWith("Notes/new-note.md"));

        CodingTools.SearchTextResult searched =
                tools.searchText("durable fact", sharedNotes.toString(), null);
        assertThat(searched.error()).isNull();
        assertThat(searched.matchCount()).isEqualTo(1);
        assertThat(searched.matches().getFirst()).contains("new-note.md:1: durable fact");
    }

    @Test
    void supportsTildeExpansionInAllowedRootsAndInputPaths() throws IOException {
        Path fakeHome = Files.createDirectories(tempDir.resolve("home"));
        Path workspace = Files.createDirectories(tempDir.resolve("workspace"));
        Path notesDir = Files.createDirectories(fakeHome.resolve("Documents/Shared Notes"));
        Files.writeString(notesDir.resolve("index.md"), "# Shared Notes\n");

        String originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", fakeHome.toString());
        try {
            TauProperties properties = props(workspace, "~/Documents/Shared Notes");
            WorkspaceSandbox sandbox = new WorkspaceSandbox(
                    properties.resolvedWorkspacePath(), properties.resolvedAllowedRootPaths());

            Path resolved = sandbox.resolveSafe("~/Documents/Shared Notes/index.md");
            assertThat(Files.readString(resolved)).contains("# Shared Notes");

            assertThatThrownBy(() -> sandbox.resolveSafe("~/Documents/Private Notes/secret.md"))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("Access denied");
        } finally {
            if (originalUserHome != null) {
                System.setProperty("user.home", originalUserHome);
            }
        }
    }

    @Test
    void rejectsTraversalPrefixCollisionAndSymlinkEscapesEvenWithAllowedRoots() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("workspace"));
        Path allowed = Files.createDirectories(tempDir.resolve("SharedNotes"));
        Path siblingPrefix = Files.createDirectories(tempDir.resolve("SharedNotesEvil"));
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "top-secret");
        Files.writeString(siblingPrefix.resolve("evil.txt"), "nope");

        Path symlinkToOutside = allowed.resolve("escape-link");
        Files.createSymbolicLink(symlinkToOutside, outside);
        Path danglingEscape = allowed.resolve("dangling-link");
        Files.createSymbolicLink(danglingEscape, outside.resolve("future-secret.txt"));

        WorkspaceSandbox sandbox = new WorkspaceSandbox(workspace, List.of(allowed));

        assertThatThrownBy(() -> sandbox.resolveSafe(siblingPrefix.resolve("evil.txt").toString()))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Access denied");
        assertThatThrownBy(() -> sandbox.resolveSafe(allowed + "/../outside/secret.txt"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Access denied");
        assertThatThrownBy(() -> sandbox.resolveSafe(symlinkToOutside.resolve("secret.txt").toString()))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("resolves via symlink outside");
        assertThatThrownBy(() -> sandbox.resolveSafe(danglingEscape.toString()))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("resolves via symlink outside");
    }

    @Test
    void allowsWritingIntoNonExistentConfiguredAllowedRoot() {
        Path workspace = tempDir.resolve("workspace");
        Path futureRoot = tempDir.resolve("future-memory");

        TauProperties properties = props(workspace, futureRoot.toString());
        WorkspaceSandbox sandbox = new WorkspaceSandbox(
                properties.resolvedWorkspacePath(), properties.resolvedAllowedRootPaths());
        CodingTools tools = new CodingTools(sandbox, properties);

        CodingTools.WriteFileResult result =
                tools.writeFile(futureRoot.resolve("Notes/first.md").toString(), "hello");
        assertThat(result.success()).isTrue();
        assertThat(Files.exists(futureRoot.resolve("Notes/first.md"))).isTrue();
    }

    private static TauProperties props(Path workspace, String... allowedRoots) {
        return new TauProperties(
                "claude-sonnet-4-6",
                workspace.toString(),
                25,
                5,
                10_000,
                500,
                100,
                Map.of(),
                List.of(allowedRoots));
    }
}
