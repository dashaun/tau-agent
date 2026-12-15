package dev.tau.agent;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds mutable runtime state for a single interactive or one-shot Tau session.
 */
public final class AgentSession {

    /**
     * Policy governing whether mutating/shell tool calls prompt for user approval.
     */
    public enum ApprovalMode {
        ASK_ALWAYS("ask-always"),
        AUTO_APPROVE("auto-approve");

        private final String cliName;

        ApprovalMode(String cliName) {
            this.cliName = cliName;
        }

        public String cliName() {
            return this.cliName;
        }

        public static Optional<ApprovalMode> parse(String rawValue) {
            if (rawValue == null || rawValue.isBlank()) {
                return Optional.empty();
            }
            return switch (rawValue.trim().toLowerCase(Locale.ROOT)) {
                case "auto-approve", "auto" -> Optional.of(AUTO_APPROVE);
                case "ask-always", "ask" -> Optional.of(ASK_ALWAYS);
                default -> Optional.empty();
            };
        }
    }

    private final String sessionId;
    private final AtomicReference<String> activeModel;
    private final AtomicReference<ApprovalMode> approvalMode = new AtomicReference<>(ApprovalMode.AUTO_APPROVE);
    private final Set<String> alwaysAllowedTools = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Path> activeTargetPath;
    private final AtomicLong lastReportedContextTokens = new AtomicLong(-1L);
    private final AtomicLong cachedEstimatedContextTokens = new AtomicLong(-1L);

    public AgentSession(String initialModel, Path initialWorkspace) {
        this(UUID.randomUUID().toString(), initialModel, initialWorkspace);
    }

    public AgentSession(String sessionId, String initialModel, Path initialWorkspace) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId must not be null");
        this.activeModel = new AtomicReference<>(Objects.requireNonNull(initialModel, "initialModel must not be null"));
        this.activeTargetPath = new AtomicReference<>(initialWorkspace);
    }

    public String sessionId() {
        return this.sessionId;
    }

    public String activeModel() {
        return this.activeModel.get();
    }

    public void setActiveModel(String model) {
        if (model != null && !model.isBlank()) {
            this.activeModel.set(model.trim());
        }
    }

    public ApprovalMode approvalMode() {
        return this.approvalMode.get();
    }

    public boolean isAutoApprove() {
        return this.approvalMode.get() == ApprovalMode.AUTO_APPROVE;
    }

    public void setApprovalMode(ApprovalMode mode) {
        Objects.requireNonNull(mode, "mode must not be null");
        this.approvalMode.set(mode);
        if (mode == ApprovalMode.ASK_ALWAYS) {
            this.alwaysAllowedTools.clear();
        }
    }

    public boolean isAlwaysAllowed(String toolName) {
        return toolName != null && this.alwaysAllowedTools.contains(toolName);
    }

    public void allowAlways(String toolName) {
        if (toolName != null && !toolName.isBlank()) {
            this.alwaysAllowedTools.add(toolName);
        }
    }

    public List<String> alwaysAllowedTools() {
        return this.alwaysAllowedTools.stream().sorted().toList();
    }

    public Path activeTargetPath() {
        return this.activeTargetPath.get();
    }

    public void setActiveTargetPath(Path targetPath) {
        if (targetPath != null) {
            this.activeTargetPath.set(targetPath);
        }
    }

    /**
     * Returns the most recent provider-reported total context token count for this session,
     * or {@code -1} if no usage has been reported yet (or after compaction/reset).
     */
    public long lastReportedContextTokens() {
        return this.lastReportedContextTokens.get();
    }

    public void setLastReportedContextTokens(long tokens) {
        if (tokens >= 0) {
            this.lastReportedContextTokens.set(tokens);
        }
    }

    public long cachedEstimatedContextTokens() {
        return this.cachedEstimatedContextTokens.get();
    }

    public void setCachedEstimatedContextTokens(long tokens) {
        if (tokens >= 0) {
            this.cachedEstimatedContextTokens.set(tokens);
        }
    }

    public void clearCachedEstimatedContextTokens() {
        this.cachedEstimatedContextTokens.set(-1L);
    }

    public void addEstimatedContextTokens(long delta) {
        if (delta > 0) {
            this.lastReportedContextTokens.updateAndGet(current -> current >= 0 ? current + delta : current);
            this.cachedEstimatedContextTokens.updateAndGet(current -> current >= 0 ? current + delta : current);
        }
    }

    public void addCachedEstimatedContextTokens(long delta) {
        if (delta > 0) {
            this.cachedEstimatedContextTokens.updateAndGet(current -> current >= 0 ? current + delta : current);
        }
    }

    public void clearReportedContextTokens() {
        this.lastReportedContextTokens.set(-1L);
    }
}
