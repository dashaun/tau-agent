package dev.tau.config;

import dev.tau.tools.WorkspaceSandbox;
import java.nio.file.Path;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties under {@code tau.sessions} controlling file-based session storage
 * and Spring AI 2.1 recursive summarization compaction ({@code WindowCompactionStrategy} +
 * {@code ChatModelSummarizer}).
 */
public record SessionProperties(String dir, CompactionProperties compaction) {

    public static final String DEFAULT_SESSIONS_DIR = "~/.tau/sessions";

    @ConstructorBinding
    public SessionProperties {
        if (dir == null || dir.isBlank()) {
            dir = DEFAULT_SESSIONS_DIR;
        }
        if (compaction == null) {
            compaction = CompactionProperties.defaults();
        }
    }

    public static SessionProperties defaults() {
        return new SessionProperties(DEFAULT_SESSIONS_DIR, CompactionProperties.defaults());
    }

    public Path resolvedSessionsPath() {
        return WorkspaceSandbox.expandUserHome(dir).toAbsolutePath().normalize();
    }

    /**
     * Configuration properties under {@code tau.sessions.compaction}.
     */
    public record CompactionProperties(
            Boolean enabled,
            Integer maxTurns,
            Integer keepLastTurns,
            Integer maxTokens,
            Integer overlapSize,
            String model,
            Integer contextThresholdPercent) {

        public static final int DEFAULT_MAX_TURNS = 0;
        public static final int DEFAULT_KEEP_LAST_TURNS = 6;
        public static final int DEFAULT_MAX_TOKENS = 0;
        public static final int DEFAULT_OVERLAP_SIZE = 2;
        public static final int DEFAULT_CONTEXT_THRESHOLD_PERCENT = 70;

        @ConstructorBinding
        public CompactionProperties {
            if (enabled == null) {
                enabled = true;
            }
            if (maxTurns == null || maxTurns < 0) {
                maxTurns = DEFAULT_MAX_TURNS;
            }
            if (keepLastTurns == null || keepLastTurns <= 0) {
                keepLastTurns = DEFAULT_KEEP_LAST_TURNS;
            }
            if (maxTokens == null || maxTokens < 0) {
                maxTokens = DEFAULT_MAX_TOKENS;
            }
            if (overlapSize == null || overlapSize < 0) {
                overlapSize = DEFAULT_OVERLAP_SIZE;
            }
            if (model != null) {
                model = model.trim();
            }
            if (contextThresholdPercent == null) {
                contextThresholdPercent = DEFAULT_CONTEXT_THRESHOLD_PERCENT;
            } else if (contextThresholdPercent < 0) {
                contextThresholdPercent = 0;
            } else if (contextThresholdPercent > 100) {
                contextThresholdPercent = 100;
            }
        }

        public CompactionProperties(
                Boolean enabled,
                Integer maxTurns,
                Integer keepLastTurns,
                Integer maxTokens,
                Integer overlapSize,
                String model) {
            this(
                    enabled,
                    maxTurns,
                    keepLastTurns,
                    maxTokens,
                    overlapSize,
                    model,
                    DEFAULT_CONTEXT_THRESHOLD_PERCENT);
        }

        public static CompactionProperties defaults() {
            return new CompactionProperties(
                    true,
                    DEFAULT_MAX_TURNS,
                    DEFAULT_KEEP_LAST_TURNS,
                    DEFAULT_MAX_TOKENS,
                    DEFAULT_OVERLAP_SIZE,
                    "",
                    DEFAULT_CONTEXT_THRESHOLD_PERCENT);
        }

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }

        public boolean hasCustomModel() {
            return model != null && !model.isBlank();
        }
    }
}
