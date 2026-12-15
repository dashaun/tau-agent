package dev.tau.agent;

import dev.tau.cli.AnsiStyle;
import java.io.PrintWriter;

/**
 * Callback interface notified of tool call lifecycle events during an agent turn.
 * Implementations can render verbose tool details inline (for classic/one-shot CLI output)
 * or route details into a dedicated UI pane while keeping the main transcript compact.
 */
public interface ToolExecutionListener {

    enum ApprovalStatus {
        AUTO_APPROVED,
        SESSION_APPROVED,
        USER_APPROVED,
        USER_DECLINED
    }

    default void onAssistantTextStart() {}

    default void onReadOnlyToolStart(String toolName, String summary, String formattedArgs) {}

    default void onMutatingToolCall(String toolName, String formattedArgs) {}

    default void onToolApproval(String toolName, ApprovalStatus status) {}

    default void onToolExecuting(String toolName) {}

    /**
     * Noted while a long-running tool (currently {@code bash}) produces output, so the UI can
     * stream progress live instead of waiting for the tool result.
     */
    default void onToolOutputStream(String toolName, String chunk) {}

    default void onToolCompleted(String toolName, boolean readOnly, String resultSummary, boolean error) {}

    default void onToolDeclined(String toolName) {}

    default void onTurnFinished() {}

    /**
     * Default inline renderer used by one-shot CLI and non-fullscreen REPL sessions.
     */
    static ToolExecutionListener inline(PrintWriter out) {
        return new ToolExecutionListener() {
            @Override
            public void onReadOnlyToolStart(String toolName, String summary, String formattedArgs) {
                out.println(AnsiStyle.cyan("● " + summary) + " " + AnsiStyle.gray(formattedArgs));
                out.flush();
            }

            @Override
            public void onMutatingToolCall(String toolName, String formattedArgs) {
                out.println(AnsiStyle.boldCyan("▶ Tool call: " + toolName) + " " + AnsiStyle.dim(formattedArgs));
                out.flush();
            }

            @Override
            public void onToolApproval(String toolName, ApprovalStatus status) {
                if (status == ApprovalStatus.AUTO_APPROVED) {
                    out.println(AnsiStyle.dim("  (auto-approved)"));
                    out.flush();
                } else if (status == ApprovalStatus.SESSION_APPROVED) {
                    out.println(AnsiStyle.dim("  (auto-approved for this session)"));
                    out.flush();
                }
            }

            @Override
            public void onToolExecuting(String toolName) {
                out.println(AnsiStyle.green("  ● Executing " + toolName + "..."));
                out.flush();
            }

            @Override
            public void onToolDeclined(String toolName) {
                out.println(AnsiStyle.yellow("  ✗ User declined " + toolName + "."));
                out.flush();
            }

            @Override
            public void onToolOutputStream(String toolName, String chunk) {
                // Chunks already end with a newline; print dim so streamed output stays
                // visually distinct from the assistant transcript.
                out.print(AnsiStyle.dim(chunk));
                out.flush();
            }
        };
    }
}
