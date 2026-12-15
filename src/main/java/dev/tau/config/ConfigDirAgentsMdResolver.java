package dev.tau.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolution;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolutionOutcome;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolver;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResource;
import org.springframework.ai.autoconfigure.agents.parser.AgentsMdReader;

/**
 * Decorates an {@link AgentsMdResolver} so an {@code AGENTS.md} file (or symlink to one) in Tau's
 * user configuration directory ({@code ~/.tau/AGENTS.md}) is automatically picked up as the
 * broadest-scope instruction document, ahead of any workspace-level {@code AGENTS.md} files.
 */
public class ConfigDirAgentsMdResolver implements AgentsMdResolver {

    private static final Logger logger = LoggerFactory.getLogger(ConfigDirAgentsMdResolver.class);

    private static final String FILE_NAME = "AGENTS.md";

    private final AgentsMdResolver delegate;
    private final AgentsMdReader reader;
    private final Path configDir;
    private final Path workingDirectory;
    private final boolean explicitLocationConfigured;
    private final String fallbackLocation;
    private final int maxDocuments;
    private final long maxDocumentSize;
    private final long maxTotalSize;

    public ConfigDirAgentsMdResolver(
            AgentsMdResolver delegate,
            AgentsMdReader reader,
            Path configDir,
            Path workingDirectory,
            boolean explicitLocationConfigured,
            String fallbackLocation,
            int maxDocuments,
            long maxDocumentSize,
            long maxTotalSize) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.reader = Objects.requireNonNull(reader, "reader must not be null");
        this.configDir = Objects.requireNonNull(configDir, "configDir must not be null")
                .toAbsolutePath()
                .normalize();
        this.workingDirectory = Objects.requireNonNull(workingDirectory, "workingDirectory must not be null")
                .toAbsolutePath()
                .normalize();
        this.explicitLocationConfigured = explicitLocationConfigured;
        this.fallbackLocation = fallbackLocation;
        this.maxDocuments = maxDocuments;
        this.maxDocumentSize = maxDocumentSize;
        this.maxTotalSize = maxTotalSize;
    }

    @Override
    public AgentsMdResolution resolve(Path target) {
        Objects.requireNonNull(target, "target must not be null");
        AgentsMdResolution workspaceResolution = delegate.resolve(target);
        if (explicitLocationConfigured) {
            return workspaceResolution;
        }

        Path configAgentsFile = configDir.resolve(FILE_NAME);
        if (!Files.isRegularFile(configAgentsFile)) {
            return workspaceResolution;
        }

        if (alreadyIncludedInWorkspace(configAgentsFile, workspaceResolution)) {
            return workspaceResolution;
        }

        byte[] bytes;
        try (InputStream inputStream = Files.newInputStream(configAgentsFile)) {
            bytes = inputStream.readNBytes((int) maxDocumentSize + 1);
        } catch (IOException ex) {
            logger.warn("Unable to read config AGENTS.md at {}", configAgentsFile, ex);
            return workspaceResolution;
        }

        if (bytes.length > maxDocumentSize) {
            logger.warn(
                    "Ignoring config AGENTS.md at {} because it exceeds the {} byte document limit",
                    configAgentsFile,
                    maxDocumentSize);
            return workspaceResolution.outcome() == AgentsMdResolutionOutcome.COMPLETE
                    ? new AgentsMdResolution(
                            workspaceResolution.target(),
                            workspaceResolution.resources(),
                            AgentsMdResolutionOutcome.SIZE_LIMIT,
                            maxDocumentSize)
                    : workspaceResolution;
        }

        AgentsMdResource configResource = new AgentsMdResource(
                formatLocation(configAgentsFile), reader.read(new String(bytes, StandardCharsets.UTF_8)));

        List<AgentsMdResource> workspaceResources = workspaceResolution.resources();
        if (fallbackLocation != null
                && workspaceResources.size() == 1
                && fallbackLocation.equals(workspaceResources.getFirst().location())) {
            workspaceResources = List.of();
        }

        if (utf8ByteSize(workspaceResolution.target(), List.of(configResource)) > maxTotalSize) {
            logger.warn(
                    "Ignoring config AGENTS.md at {} because it exceeds the {} byte aggregate limit",
                    configAgentsFile,
                    maxTotalSize);
            return workspaceResolution.outcome() == AgentsMdResolutionOutcome.COMPLETE
                    ? new AgentsMdResolution(
                            workspaceResolution.target(),
                            workspaceResources,
                            AgentsMdResolutionOutcome.SIZE_LIMIT,
                            maxTotalSize)
                    : workspaceResolution;
        }

        List<AgentsMdResource> combined = new ArrayList<>(1 + workspaceResources.size());
        combined.add(configResource);

        AgentsMdResolutionOutcome outcome = workspaceResolution.outcome();
        long configuredLimit = workspaceResolution.configuredLimit();

        for (AgentsMdResource resource : workspaceResources) {
            if (combined.size() >= maxDocuments) {
                logger.warn("Stopped AGENTS.md composition at the configured document limit of {}", maxDocuments);
                outcome = AgentsMdResolutionOutcome.DOCUMENT_LIMIT;
                configuredLimit = maxDocuments;
                break;
            }
            List<AgentsMdResource> candidate = new ArrayList<>(combined.size() + 1);
            candidate.addAll(combined);
            candidate.add(resource);
            if (utf8ByteSize(workspaceResolution.target(), candidate) > maxTotalSize) {
                logger.warn(
                        "Stopped AGENTS.md composition before exceeding the {} byte aggregate limit", maxTotalSize);
                outcome = AgentsMdResolutionOutcome.SIZE_LIMIT;
                configuredLimit = maxTotalSize;
                break;
            }
            combined.add(resource);
        }

        return new AgentsMdResolution(workspaceResolution.target(), combined, outcome, configuredLimit);
    }

    private boolean alreadyIncludedInWorkspace(Path configAgentsFile, AgentsMdResolution workspaceResolution) {
        if (workspaceResolution.resources().isEmpty()) {
            return false;
        }
        Path boundary = discoveryBoundary(workspaceResolution.target());
        if (boundary == null) {
            return false;
        }
        for (AgentsMdResource resource : workspaceResolution.resources()) {
            try {
                Path candidate = boundary.resolve(resource.location());
                if (Files.isRegularFile(candidate) && Files.isSameFile(configAgentsFile, candidate)) {
                    return true;
                }
            } catch (InvalidPathException | IOException ignored) {
                // Non-filesystem or unresolvable resource location; continue checking
            }
        }
        return false;
    }

    private Path discoveryBoundary(Path target) {
        Path directory = Files.isDirectory(target) ? target : target.getParent();
        if (directory == null) {
            return null;
        }
        for (Path current = directory; current != null; current = current.getParent()) {
            if (Files.exists(current.resolve(".git"))) {
                return current;
            }
        }
        return directory.startsWith(workingDirectory) ? workingDirectory : null;
    }

    private static long utf8ByteSize(Path target, List<AgentsMdResource> resources) {
        return new AgentsMdResolution(target, resources)
                .toSystemPromptContext()
                .getBytes(StandardCharsets.UTF_8)
                .length;
    }

    static String formatLocation(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        String userHome = System.getProperty("user.home");
        if (userHome != null && !userHome.isBlank()) {
            Path homePath = Path.of(userHome).toAbsolutePath().normalize();
            if (normalized.startsWith(homePath) && !normalized.equals(homePath)) {
                return "~/" + homePath.relativize(normalized).toString().replace('\\', '/');
            }
        }
        return normalized.toString();
    }
}
