package dev.tau.agent;

/**
 * Callback interface for synchronous human-in-the-loop approval of mutating or shell tool calls.
 */
@FunctionalInterface
public interface ToolApprovalHandler {

    enum ApprovalDecision {
        YES,
        NO,
        ALWAYS
    }

    ApprovalDecision requestApproval(String toolName, String formattedArguments);
}
