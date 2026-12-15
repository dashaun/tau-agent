package dev.tau.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolution;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolutionOutcome;
import org.springframework.ai.autoconfigure.agents.discovery.FilesystemAgentsMdResolver;
import org.springframework.ai.autoconfigure.agents.parser.AgentsMdReader;
import org.springframework.core.io.DefaultResourceLoader;

@ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ)
class ConfigDirAgentsMdResolverTests {

    @TempDir
    Path tempDir;

    private Path configDir;
    private Path workspace;

    @BeforeEach
    void setUp() throws IOException {
        this.configDir = Files.createDirectories(tempDir.resolve("config"));
        this.workspace = Files.createDirectories(tempDir.resolve("workspace"));
    }

    @Test
    void picksUpConfigDirAgentsMdWhenWorkspaceHasNone() throws IOException {
        Files.writeString(configDir.resolve("AGENTS.md"), "# Global Rules\nAlways use Java 25.");

        AgentsMdResolution resolution = createResolver(configDir, workspace).resolve(workspace);

        assertThat(resolution.outcome()).isEqualTo(AgentsMdResolutionOutcome.COMPLETE);
        assertThat(resolution.resources()).hasSize(1);
        assertThat(resolution.resources().getFirst().document().content()).contains("Always use Java 25.");
        assertThat(resolution.toSystemPromptContext()).contains("Always use Java 25.");
    }

    @Test
    void placesConfigDirAgentsMdBeforeWorkspaceAgentsMdSoWorkspaceTakesPrecedence() throws IOException {
        Files.createDirectories(workspace.resolve(".git"));
        Files.writeString(configDir.resolve("AGENTS.md"), "# Global Rule\nGlobal default.");
        Files.writeString(workspace.resolve("AGENTS.md"), "# Project Rule\nProject override.");

        AgentsMdResolution resolution = createResolver(configDir, workspace).resolve(workspace);

        assertThat(resolution.outcome()).isEqualTo(AgentsMdResolutionOutcome.COMPLETE);
        assertThat(resolution.resources()).hasSize(2);
        assertThat(resolution.resources().get(0).document().content()).contains("Global default.");
        assertThat(resolution.resources().get(1).location()).isEqualTo("AGENTS.md");
        assertThat(resolution.resources().get(1).document().content()).contains("Project override.");

        String promptContext = resolution.toSystemPromptContext();
        assertThat(promptContext).contains("broadest scope to closest scope");
        assertThat(promptContext.indexOf("Global default.")).isLessThan(promptContext.indexOf("Project override."));
    }

    @Test
    void followsSymlinkedConfigDirAgentsMdAndDeduplicatesSameFile() throws IOException {
        Path sharedRepo = Files.createDirectories(tempDir.resolve("shared-agents-repo"));
        Files.createDirectories(sharedRepo.resolve(".git"));
        Path sharedFile = sharedRepo.resolve("AGENTS.md");
        Files.writeString(sharedFile, "# Shared Global Rules\nSymlinked rules.");
        Files.createSymbolicLink(configDir.resolve("AGENTS.md"), sharedFile);

        // Unrelated workspace picks up the symlinked config AGENTS.md
        AgentsMdResolution otherResolution = createResolver(configDir, workspace).resolve(workspace);
        assertThat(otherResolution.resources()).hasSize(1);
        assertThat(otherResolution.resources().getFirst().document().content()).contains("Symlinked rules.");

        // Inside the symlink target repo itself, it is not duplicated
        AgentsMdResolution sameRepoResolution = createResolver(configDir, sharedRepo).resolve(sharedRepo);
        assertThat(sameRepoResolution.resources()).hasSize(1);
        assertThat(sameRepoResolution.resources().getFirst().location()).isEqualTo("AGENTS.md");

        // When working directory IS configDir itself (with a regular file), it is not duplicated
        Path selfConfigDir = Files.createDirectories(tempDir.resolve("self-config"));
        Files.writeString(selfConfigDir.resolve("AGENTS.md"), "# Config Dir Rules");
        AgentsMdResolution selfDirResolution = createResolver(selfConfigDir, selfConfigDir).resolve(selfConfigDir);
        assertThat(selfDirResolution.resources()).hasSize(1);
        assertThat(selfDirResolution.resources().getFirst().location()).isEqualTo("AGENTS.md");
    }

    @Test
    void returnsWorkspaceOnlyWhenConfigDirHasNoAgentsMd() throws IOException {
        Files.writeString(workspace.resolve("AGENTS.md"), "# Workspace Only");

        AgentsMdResolution resolution = createResolver(configDir, workspace).resolve(workspace);

        assertThat(resolution.resources()).hasSize(1);
        assertThat(resolution.resources().getFirst().location()).isEqualTo("AGENTS.md");
        assertThat(resolution.resources().getFirst().document().content()).contains("Workspace Only");
    }

    @Test
    void respectsExplicitLocationOverride() throws IOException {
        Path explicitFile = tempDir.resolve("explicit-AGENTS.md");
        Files.writeString(configDir.resolve("AGENTS.md"), "# Config Rules");
        Files.writeString(explicitFile, "# Explicit Rules");

        ConfigDirAgentsMdResolver resolver = createResolver(
                configDir, workspace, explicitFile.toUri().toString(), 16, 64 * 1024, 256 * 1024);

        AgentsMdResolution resolution = resolver.resolve(workspace);

        assertThat(resolution.resources()).hasSize(1);
        assertThat(resolution.resources().getFirst().document().content()).contains("Explicit Rules");
        assertThat(resolution.toSystemPromptContext()).doesNotContain("Config Rules");
    }

    @Test
    void enforcesMaxDocumentSizeAndMaxDocumentsLimits() throws IOException {
        Files.writeString(configDir.resolve("AGENTS.md"), "12345678901234567890");
        Files.writeString(workspace.resolve("AGENTS.md"), "short");

        AgentsMdResolution oversized =
                createResolver(configDir, workspace, null, 16, 10, 256 * 1024).resolve(workspace);
        assertThat(oversized.outcome()).isEqualTo(AgentsMdResolutionOutcome.SIZE_LIMIT);
        assertThat(oversized.resources()).hasSize(1);
        assertThat(oversized.resources().getFirst().location()).isEqualTo("AGENTS.md");

        AgentsMdResolution maxDocs =
                createResolver(configDir, workspace, null, 1, 64 * 1024, 256 * 1024).resolve(workspace);
        assertThat(maxDocs.outcome()).isEqualTo(AgentsMdResolutionOutcome.DOCUMENT_LIMIT);
        assertThat(maxDocs.resources()).hasSize(1);
        assertThat(maxDocs.resources().getFirst().document().content()).isEqualTo("12345678901234567890");
    }

    private static ConfigDirAgentsMdResolver createResolver(Path configDir, Path workspace) {
        return createResolver(configDir, workspace, null, 16, 64 * 1024, 256 * 1024);
    }

    private static ConfigDirAgentsMdResolver createResolver(
            Path configDir,
            Path workspace,
            String explicitLocation,
            int maxDocuments,
            long maxDocumentSize,
            long maxTotalSize) {
        AgentsMdReader reader = new AgentsMdReader();
        FilesystemAgentsMdResolver delegate = new FilesystemAgentsMdResolver(
                reader,
                new DefaultResourceLoader(),
                explicitLocation,
                "classpath:AGENTS.md",
                workspace,
                32,
                maxDocuments,
                maxDocumentSize,
                maxTotalSize);
        return new ConfigDirAgentsMdResolver(
                delegate,
                reader,
                configDir,
                workspace,
                explicitLocation != null,
                "classpath:AGENTS.md",
                maxDocuments,
                maxDocumentSize,
                maxTotalSize);
    }
}
