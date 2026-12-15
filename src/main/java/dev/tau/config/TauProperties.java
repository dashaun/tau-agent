package dev.tau.config;

import dev.tau.tools.WorkspaceSandbox;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties for the Tau coding agent.
 */
@ConfigurationProperties(prefix = "tau")
public record TauProperties(
        String model,
        String workspaceDir,
        int maxTurns,
        int commandTimeoutSeconds,
        int maxOutputChars,
        int defaultReadLines,
        int maxSearchMatches,
        Map<String, ModelConfig> models,
        List<String> allowedRoots,
        SessionProperties sessions,
        Map<String, GatewayConfig> gateways) {

    @ConstructorBinding
    public TauProperties {
        if (model == null || model.isBlank()) {
            model = "claude-sonnet-4-6";
        }
        if (workspaceDir == null || workspaceDir.isBlank()) {
            workspaceDir = System.getProperty("user.dir");
        }
        if (maxTurns < 0) {
            maxTurns = 0;
        }
        if (commandTimeoutSeconds <= 0) {
            commandTimeoutSeconds = 30;
        }
        if (maxOutputChars <= 0) {
            maxOutputChars = 10_000;
        }
        if (defaultReadLines <= 0) {
            defaultReadLines = 500;
        }
        if (maxSearchMatches <= 0) {
            maxSearchMatches = 100;
        }
        if (models == null || models.isEmpty()) {
            models = Map.of();
        } else {
            models = Collections.unmodifiableMap(new LinkedHashMap<>(models));
        }
        if (allowedRoots == null || allowedRoots.isEmpty()) {
            allowedRoots = List.of();
        } else {
            List<String> cleaned = new ArrayList<>(allowedRoots.size());
            for (String root : allowedRoots) {
                if (root != null && !root.isBlank()) {
                    cleaned.add(root.trim());
                }
            }
            allowedRoots = List.copyOf(cleaned);
        }
        if (sessions == null) {
            sessions = SessionProperties.defaults();
        }
        if (gateways == null || gateways.isEmpty()) {
            gateways = Map.of();
        } else {
            gateways = Collections.unmodifiableMap(new LinkedHashMap<>(gateways));
        }
    }

    public TauProperties(
            String model,
            String workspaceDir,
            int maxTurns,
            int commandTimeoutSeconds,
            int maxOutputChars,
            int defaultReadLines,
            int maxSearchMatches) {
        this(
                model,
                workspaceDir,
                maxTurns,
                commandTimeoutSeconds,
                maxOutputChars,
                defaultReadLines,
                maxSearchMatches,
                Map.of(),
                List.of(),
                SessionProperties.defaults(),
                Map.of());
    }

    public TauProperties(
            String model,
            String workspaceDir,
            int maxTurns,
            int commandTimeoutSeconds,
            int maxOutputChars,
            int defaultReadLines,
            int maxSearchMatches,
            Map<String, ModelConfig> models) {
        this(
                model,
                workspaceDir,
                maxTurns,
                commandTimeoutSeconds,
                maxOutputChars,
                defaultReadLines,
                maxSearchMatches,
                models,
                List.of(),
                SessionProperties.defaults(),
                Map.of());
    }

    public TauProperties(
            String model,
            String workspaceDir,
            int maxTurns,
            int commandTimeoutSeconds,
            int maxOutputChars,
            int defaultReadLines,
            int maxSearchMatches,
            Map<String, ModelConfig> models,
            List<String> allowedRoots) {
        this(
                model,
                workspaceDir,
                maxTurns,
                commandTimeoutSeconds,
                maxOutputChars,
                defaultReadLines,
                maxSearchMatches,
                models,
                allowedRoots,
                SessionProperties.defaults(),
                Map.of());
    }

    public TauProperties(
            String model,
            String workspaceDir,
            int maxTurns,
            int commandTimeoutSeconds,
            int maxOutputChars,
            int defaultReadLines,
            int maxSearchMatches,
            Map<String, ModelConfig> models,
            List<String> allowedRoots,
            SessionProperties sessions) {
        this(
                model,
                workspaceDir,
                maxTurns,
                commandTimeoutSeconds,
                maxOutputChars,
                defaultReadLines,
                maxSearchMatches,
                models,
                allowedRoots,
                sessions,
                Map.of());
    }

    public Path resolvedWorkspacePath() {
        return WorkspaceSandbox.expandUserHome(workspaceDir).toAbsolutePath().normalize();
    }

    public List<Path> resolvedAllowedRootPaths() {
        if (allowedRoots.isEmpty()) {
            return List.of();
        }
        Path workspace = resolvedWorkspacePath();
        List<Path> resolved = new ArrayList<>(allowedRoots.size());
        for (String entry : allowedRoots) {
            Path candidate = WorkspaceSandbox.expandUserHome(entry);
            Path absolute = candidate.isAbsolute()
                    ? candidate.normalize()
                    : workspace.resolve(candidate).normalize();
            resolved.add(absolute);
        }
        return List.copyOf(resolved);
    }
}
