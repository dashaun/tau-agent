package dev.tau.cli;

import dev.tau.agent.AgentSession.ApprovalMode;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;

/**
 * Immutable snapshot of the status fields shown in Tau's full-screen footer:
 * Model, Context size with % full, CWD, Session ID, Approval mode, and optional live activity status.
 */
record FooterState(
        String modelName,
        long contextTokensUsed,
        int contextWindowTokens,
        Path cwd,
        String sessionId,
        ApprovalMode approvalMode,
        String activityStatus) {

    static final String[] SPINNER_FRAMES = {"⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"};

    private static final AttributedStyle SEP_STYLE = AttributedStyle.DEFAULT.faint();
    private static final AttributedStyle LABEL_STYLE = AttributedStyle.DEFAULT.faint();
    private static final AttributedStyle MODEL_STYLE =
            AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.CYAN);
    private static final AttributedStyle SESSION_STYLE =
            AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN);
    private static final AttributedStyle CWD_STYLE = AttributedStyle.DEFAULT;
    private static final AttributedStyle CONTEXT_OK_STYLE = AttributedStyle.DEFAULT;
    private static final AttributedStyle CONTEXT_WARN_STYLE =
            AttributedStyle.DEFAULT.foreground(AttributedStyle.YELLOW);
    private static final AttributedStyle CONTEXT_HIGH_STYLE =
            AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.RED);
    private static final AttributedStyle AUTO_APPROVE_STYLE =
            AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.YELLOW);
    private static final AttributedStyle ASK_ALWAYS_STYLE =
            AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.GREEN);
    private static final AttributedStyle ACTIVITY_STYLE =
            AttributedStyle.DEFAULT.bold().foreground(109, 179, 63);
    private static final AttributedStyle ACTIVITY_HINT_STYLE = AttributedStyle.DEFAULT.faint();

    private static final String SEPARATOR = " │ ";
    private static final int MIN_INLINE_CWD_WIDTH = 12;

    FooterState(
            String modelName,
            long contextTokensUsed,
            int contextWindowTokens,
            Path cwd,
            String sessionId,
            ApprovalMode approvalMode) {
        this(modelName, contextTokensUsed, contextWindowTokens, cwd, sessionId, approvalMode, "");
    }

    FooterState withActivityStatus(String status) {
        return new FooterState(
                modelName,
                contextTokensUsed,
                contextWindowTokens,
                cwd,
                sessionId,
                approvalMode,
                status != null ? status : "");
    }

    static String formatActivityStatus(String message, int frameIndex) {
        String spinner = SPINNER_FRAMES[Math.floorMod(frameIndex, SPINNER_FRAMES.length)];
        String label = (message == null || message.isBlank()) ? "thinking..." : message.trim();
        return spinner + " " + label + " (Esc cancel)";
    }

    int contextPercent() {
        if (contextWindowTokens <= 0 || contextTokensUsed <= 0) {
            return 0;
        }
        long rounded = Math.round((contextTokensUsed * 100.0) / contextWindowTokens);
        return (int) Math.max(0L, Math.min(100L, rounded));
    }

    String formattedContext() {
        String used = formatTokenCount(Math.max(0L, contextTokensUsed));
        String total = formatTokenCount(Math.max(0, contextWindowTokens));
        return used + "/" + total + " (" + contextPercent() + "%)";
    }

    static String formatTokenCount(long tokens) {
        if (tokens < 1_000L) {
            return Long.toString(tokens);
        }
        if (tokens < 100_000L) {
            double k = tokens / 1_000.0;
            String formatted = String.format(Locale.ROOT, "%.1fk", k);
            return formatted.endsWith(".0k") ? formatted.substring(0, formatted.length() - 3) + "k" : formatted;
        }
        if (tokens < 1_000_000L) {
            return Math.round(tokens / 1_000.0) + "k";
        }
        double m = tokens / 1_000_000.0;
        String formatted = String.format(Locale.ROOT, "%.1fM", m);
        return formatted.endsWith(".0M") ? formatted.substring(0, formatted.length() - 3) + "M" : formatted;
    }

    static String shortSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "-";
        }
        return sessionId.length() > 12 ? sessionId.substring(0, 8) : sessionId;
    }

    static String abbreviateCwd(Path cwd, String userHome, int maxWidth) {
        String raw = cwd != null ? cwd.toString() : ".";
        if (userHome != null && !userHome.isBlank()) {
            String normalizedHome = userHome.endsWith("/") && userHome.length() > 1
                    ? userHome.substring(0, userHome.length() - 1)
                    : userHome;
            if (raw.equals(normalizedHome)) {
                raw = "~";
            } else if (raw.startsWith(normalizedHome + "/")) {
                raw = "~" + raw.substring(normalizedHome.length());
            }
        }
        if (maxWidth <= 0 || raw.length() <= maxWidth) {
            return raw;
        }
        if (maxWidth <= 3) {
            return raw.substring(0, maxWidth);
        }
        if (raw.startsWith("~/") && maxWidth >= 8) {
            int tailLen = maxWidth - 5; // "~/..." = 5 chars
            return "~/..." + raw.substring(raw.length() - tailLen);
        }
        int tailLen = maxWidth - 3; // "..." = 3 chars
        return "..." + raw.substring(raw.length() - tailLen);
    }

    List<AttributedString> renderFooter(int width) {
        return renderFooter(width, System.getProperty("user.home", ""));
    }

    List<AttributedString> renderFooter(int width, String userHome) {
        int safeWidth = Math.max(20, width);
        String modelText = modelName != null && !modelName.isBlank() ? modelName : "unknown";
        String contextText = formattedContext();
        String sessionText = shortSessionId(sessionId);
        ApprovalMode mode = approvalMode != null ? approvalMode : ApprovalMode.AUTO_APPROVE;
        String approvalText = mode.cliName();
        String statusText = activityStatus != null ? activityStatus.trim() : "";
        boolean hasStatus = !statusText.isEmpty();

        // Single-line layout: " <model> │ ctx <used/max (pct%)> │ <cwd> │ sid <id> │ <approval>[ │ <status>]"
        int fixedLength = 1
                + modelText.length()
                + SEPARATOR.length()
                + "ctx ".length()
                + contextText.length()
                + SEPARATOR.length()
                + SEPARATOR.length()
                + "sid ".length()
                + sessionText.length()
                + SEPARATOR.length()
                + approvalText.length()
                + (hasStatus ? SEPARATOR.length() + statusText.length() : 0);

        int availableForCwd = safeWidth - fixedLength;
        if (availableForCwd >= MIN_INLINE_CWD_WIDTH) {
            String cwdText = abbreviateCwd(cwd, userHome, availableForCwd);
            AttributedStringBuilder line = new AttributedStringBuilder();
            line.append(" ");
            line.styled(MODEL_STYLE, modelText);
            line.styled(SEP_STYLE, SEPARATOR);
            line.styled(LABEL_STYLE, "ctx ");
            line.styled(contextStyle(), contextText);
            line.styled(SEP_STYLE, SEPARATOR);
            line.styled(CWD_STYLE, cwdText);
            line.styled(SEP_STYLE, SEPARATOR);
            line.styled(LABEL_STYLE, "sid ");
            line.styled(SESSION_STYLE, sessionText);
            line.styled(SEP_STYLE, SEPARATOR);
            line.styled(approvalStyle(mode), approvalText);
            if (hasStatus) {
                line.styled(SEP_STYLE, SEPARATOR);
                appendActivityStatus(line, statusText);
            }
            return List.of(fitToWidth(line.toAttributedString(), safeWidth));
        }

        // Narrow terminal or active spinner fallback: 2 clean rows so no field is dropped
        AttributedStringBuilder row1 = new AttributedStringBuilder();
        row1.append(" ");
        row1.styled(MODEL_STYLE, modelText);
        row1.styled(SEP_STYLE, SEPARATOR);
        row1.styled(LABEL_STYLE, "ctx ");
        row1.styled(contextStyle(), contextText);
        row1.styled(SEP_STYLE, SEPARATOR);
        if (hasStatus) {
            appendActivityStatus(row1, statusText);
        } else {
            row1.styled(approvalStyle(mode), approvalText);
        }

        int row2Fixed = 1
                + SEPARATOR.length()
                + "sid ".length()
                + sessionText.length()
                + (hasStatus ? SEPARATOR.length() + approvalText.length() : 0);
        String cwdText = abbreviateCwd(cwd, userHome, Math.max(6, safeWidth - row2Fixed));
        AttributedStringBuilder row2 = new AttributedStringBuilder();
        row2.append(" ");
        row2.styled(CWD_STYLE, cwdText);
        row2.styled(SEP_STYLE, SEPARATOR);
        row2.styled(LABEL_STYLE, "sid ");
        row2.styled(SESSION_STYLE, sessionText);
        if (hasStatus) {
            row2.styled(SEP_STYLE, SEPARATOR);
            row2.styled(approvalStyle(mode), approvalText);
        }

        return List.of(
                fitToWidth(row1.toAttributedString(), safeWidth),
                fitToWidth(row2.toAttributedString(), safeWidth));
    }

    private static void appendActivityStatus(AttributedStringBuilder line, String statusText) {
        int hintStart = statusText.indexOf(" (");
        if (hintStart > 0) {
            line.styled(ACTIVITY_STYLE, statusText.substring(0, hintStart));
            line.styled(ACTIVITY_HINT_STYLE, statusText.substring(hintStart));
        } else {
            line.styled(ACTIVITY_STYLE, statusText);
        }
    }

    private AttributedStyle contextStyle() {
        int pct = contextPercent();
        if (pct >= 90) {
            return CONTEXT_HIGH_STYLE;
        }
        if (pct >= 70) {
            return CONTEXT_WARN_STYLE;
        }
        return CONTEXT_OK_STYLE;
    }

    private static AttributedStyle approvalStyle(ApprovalMode mode) {
        return mode == ApprovalMode.AUTO_APPROVE ? AUTO_APPROVE_STYLE : ASK_ALWAYS_STYLE;
    }

    private static AttributedString fitToWidth(AttributedString text, int width) {
        if (text.columnLength() <= width) {
            return text;
        }
        return text.columnSubSequence(0, width);
    }
}
