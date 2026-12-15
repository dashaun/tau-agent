package dev.tau.cli;

import dev.tau.agent.ToolApprovalHandler.ApprovalDecision;
import dev.tau.agent.ToolExecutionListener;
import dev.tau.tools.WorkspaceSandbox;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import org.jline.keymap.BindingReader;
import org.jline.keymap.KeyMap;
import org.jline.reader.impl.LineReaderImpl;
import org.jline.terminal.Attributes;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;
import org.jline.utils.Display;
import org.jline.utils.InfoCmp.Capability;
import org.jline.utils.NonBlockingReader;
import org.jline.utils.WCWidth;

/**
 * Full-screen JLine 3 terminal interface for Tau:
 * <ul>
 *   <li>Scrollable main conversation viewport at the top (mouse wheel / trackpad + keyboard scroll).</li>
 *   <li>Optional right-hand tool activity pane (hidden by default, toggled with {@code Ctrl+T} or {@code /tools}),
 *       while compact green symbols ({@code ●} / {@code ▶}) stay on a single line in the main viewport.</li>
 *   <li>Thin horizontal divider above the input section with scroll, queued-prompt, and tool count indicators.</li>
 *   <li>Always-live pinned input section (editable even while the agent is thinking) with inline paste compaction
 *       ({@code [pasted # lines]}), slash-command and model-name completion, FIFO prompt queueing,
 *       immediate send ({@code Tab} / {@code Alt+Enter}), {@code Esc} cancellation, command history,
 *       and inline tool approval prompts.</li>
 *   <li>Thin horizontal divider below the input section.</li>
 *   <li>Live footer showing Model, live Context size + % full, CWD, Session ID, Approval mode, and an
 *       animated Spring-green thinking spinner when busy.</li>
 * </ul>
 */
final class TauFullScreenUi implements AutoCloseable {

    private static final int MAX_OUTPUT_LINES = 10_000;
    private static final int MAX_INPUT_ROWS = 5;
    private static final int MAX_HISTORY_ENTRIES = 500;
    private static final long AMBIGUOUS_KEY_TIMEOUT_MS = 100L;
    private static final long SPINNER_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(100L);
    private static final long DOUBLE_CLICK_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(400L);
    private static final int MOUSE_WHEEL_LINES = 3;
    private static final int KEY_STEP_SCROLL_LINES = 3;
    private static final int MIN_SPLIT_WIDTH = 36;
    private static final int MIN_MAIN_PANE_WIDTH = 20;
    private static final int MIN_TOOL_PANE_WIDTH = 28;
    private static final int MAX_TOOL_PANE_WIDTH = 56;

    // Enable VT200 button-event (click, drag, release, wheel) tracking + SGR extended coordinates
    static final String MOUSE_TRACKING_ON = "\u001b[?1002h\u001b[?1006h";
    static final String MOUSE_TRACKING_OFF = "\u001b[?1006l\u001b[?1002l\u001b[?1000l";

    private static final AttributedStyle SEPARATOR_STYLE = AttributedStyle.DEFAULT.faint();
    private static final AttributedStyle SCROLL_BADGE_STYLE =
            AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN);
    private static final AttributedStyle QUEUE_BADGE_STYLE =
            AttributedStyle.DEFAULT.foreground(AttributedStyle.YELLOW);
    private static final AttributedStyle TOOL_BADGE_STYLE =
            AttributedStyle.DEFAULT.foreground(109, 179, 63);
    private static final AttributedStyle COPIED_BADGE_STYLE =
            AttributedStyle.DEFAULT.foreground(109, 179, 63);
    private static final AttributedStyle TOOL_HEADER_STYLE =
            AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.CYAN);
    private static final AttributedStyle TOOL_HINT_STYLE = AttributedStyle.DEFAULT.faint();
    private static final AttributedStyle PROMPT_TAU_STYLE =
            AttributedStyle.DEFAULT.bold().foreground(109, 179, 63);
    private static final AttributedStyle PROMPT_ARROW_STYLE = AttributedStyle.DEFAULT.faint();
    static final AttributedStyle USER_INPUT_STYLE =
            AttributedStyle.DEFAULT.foreground(109, 179, 63);
    private static final AttributedStyle PASTE_PLACEHOLDER_STYLE =
            AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN);
    private static final AttributedStyle APPROVAL_PROMPT_STYLE =
            AttributedStyle.DEFAULT.bold().foreground(AttributedStyle.YELLOW);

    record SubmittedPrompt(String displayLine, String expandedLine) {}

    record ScreenFrame(List<AttributedString> lines, int cursorRow, int cursorCol) {}

    record PaneLayout(int totalWidth, int mainWidth, int toolWidth, boolean splitActive) {}

    enum BusyTurnResult {
        COMPLETED,
        CANCELLED,
        SEND_QUEUED_NOW
    }

    record MouseEvent(int button, int col, int row, boolean release) {
        boolean isWheelUp() {
            return !release && (button & 64) != 0 && (button & 3) == 0;
        }

        boolean isWheelDown() {
            return !release && (button & 64) != 0 && (button & 3) == 1;
        }

        boolean isLeftPress() {
            return !release && (button & 64) == 0 && (button & 32) == 0 && (button & 3) == 0;
        }

        boolean isLeftDrag() {
            return !release && (button & 64) == 0 && (button & 32) != 0 && (button & 3) == 0;
        }

        boolean isLeftRelease() {
            return (release && (button & 64) == 0 && (button & 3) == 0)
                    || (!release && (button & 64) == 0 && (button & 32) == 0 && (button & 3) == 3);
        }
    }

    record TextSelection(
            int anchorRow,
            int anchorCol,
            int activeRow,
            int activeCol,
            int minCol,
            int maxColExclusive,
            boolean dragging,
            boolean active) {

        int startRow() {
            return (anchorRow < activeRow || (anchorRow == activeRow && anchorCol <= activeCol))
                    ? anchorRow
                    : activeRow;
        }

        int startCol() {
            return (anchorRow < activeRow || (anchorRow == activeRow && anchorCol <= activeCol))
                    ? anchorCol
                    : activeCol;
        }

        int endRow() {
            return (anchorRow < activeRow || (anchorRow == activeRow && anchorCol <= activeCol))
                    ? activeRow
                    : anchorRow;
        }

        int endCol() {
            return (anchorRow < activeRow || (anchorRow == activeRow && anchorCol <= activeCol))
                    ? activeCol
                    : anchorCol;
        }
    }

    private record PendingApproval(String toolName, CompletableFuture<ApprovalDecision> future) {}

    private enum InputAction {
        SELF_INSERT,
        ENTER,
        SEND_NOW,
        ESCAPE,
        BACKSPACE,
        DELETE,
        LEFT,
        RIGHT,
        WORD_LEFT,
        WORD_RIGHT,
        HOME,
        END,
        KILL_TO_END,
        KILL_LINE,
        DELETE_WORD_BACKWARD,
        HISTORY_UP,
        HISTORY_DOWN,
        PAGE_UP,
        PAGE_DOWN,
        SCROLL_LINE_UP,
        SCROLL_LINE_DOWN,
        SCROLL_STEP_UP,
        SCROLL_STEP_DOWN,
        SCROLL_TOP,
        SCROLL_BOTTOM,
        SCROLL_PAGE_UP_TOOLS,
        SCROLL_PAGE_DOWN_TOOLS,
        TOGGLE_TOOL_PANE,
        MOUSE_SGR,
        MOUSE_X10,
        BRACKETED_PASTE,
        INTERRUPT,
        EOF_OR_DELETE,
        REDRAW,
        NOOP
    }

    private final Terminal terminal;
    private final Path historyFile;
    private final PasteStore pasteStore;
    private final Consumer<String> clipboardWriter;
    private final Supplier<List<String>> modelNames;
    private final WorkspaceSandbox mentionSandbox;
    private final OutputLog outputLog = new OutputLog();
    private final OutputLog toolLog = new OutputLog();
    private final List<String> history = new ArrayList<>();
    private final Deque<SubmittedPrompt> queuedPrompts = new ArrayDeque<>();
    private final List<String> currentToolSymbols = new ArrayList<>();
    private final Object renderLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<PendingApproval> pendingApproval = new AtomicReference<>();
    private final PrintWriter outputWriter;

    private volatile Supplier<FooterState> activeFooterSupplier;

    private Display display;
    private BindingReader bindingReader;
    private KeyMap<InputAction> keyMap;
    private Attributes previousAttributes;
    private Terminal.SignalHandler previousWinchHandler;
    private Thread shutdownHook;
    private PrintStream previousSystemOut;
    private PrintStream previousSystemErr;

    private int width;
    private int height;

    // Right-side tool activity pane state (guarded by renderLock; hidden by default)
    private boolean toolPaneOpen = false;
    private int toolCallCount = 0;
    private boolean inToolSymbolRun = false;

    // Mouse text selection & copy state (guarded by renderLock)
    private TextSelection textSelection = null;
    private List<AttributedString> lastRenderedFrame = List.of();
    private String copiedNotice = "";
    private long lastClickTimeNanos = 0L;
    private int lastClickRow = -1;
    private int lastClickCol = -1;
    private int clickCount = 0;

    // Input editing state (guarded by renderLock)
    private final StringBuilder inputBuffer = new StringBuilder();
    private int inputCursor = 0;
    private int historyIndex = -1;
    private String historyDraft = "";

    // Slash-command completion state for Tab (guarded by renderLock). `completionBuffer` is the
    // input content right after the last applied completion, so a Tab with that exact content
    // continues cycling through the captured candidate list.
    private List<String> completionCandidates = null;
    private int completionIndex = -1;
    private String completionBuffer = null;

    // Status / approval / cancellation state (guarded by renderLock)
    private boolean busy = false;
    private String busyMessage = "";
    private int spinnerFrame = 0;
    private AtomicBoolean activeCancelSignal = null;
    private String approvalPrompt = null;
    private final StringBuilder approvalBuffer = new StringBuilder();
    private FooterState currentFooter;

    TauFullScreenUi(Terminal terminal, Path historyFile, FooterState initialFooter) {
        this(terminal, historyFile, initialFooter, new PasteStore(), null, null, null);
    }

    TauFullScreenUi(
            Terminal terminal,
            Path historyFile,
            FooterState initialFooter,
            PasteStore pasteStore,
            Consumer<String> clipboardWriter) {
        this(terminal, historyFile, initialFooter, pasteStore, clipboardWriter, null, null);
    }

    TauFullScreenUi(
            Terminal terminal,
            Path historyFile,
            FooterState initialFooter,
            Supplier<List<String>> modelNames) {
        this(terminal, historyFile, initialFooter, new PasteStore(), null, modelNames, null);
    }

    TauFullScreenUi(
            Terminal terminal,
            Path historyFile,
            FooterState initialFooter,
            Supplier<List<String>> modelNames,
            WorkspaceSandbox mentionSandbox) {
        this(terminal, historyFile, initialFooter, new PasteStore(), null, modelNames, mentionSandbox);
    }

    TauFullScreenUi(
            Terminal terminal,
            Path historyFile,
            FooterState initialFooter,
            PasteStore pasteStore,
            Consumer<String> clipboardWriter,
            Supplier<List<String>> modelNames,
            WorkspaceSandbox mentionSandbox) {
        this.terminal = terminal;
        this.historyFile = historyFile;
        this.currentFooter = initialFooter;
        this.pasteStore = pasteStore;
        this.clipboardWriter = clipboardWriter != null ? clipboardWriter : this::copyToClipboard;
        this.modelNames = modelNames != null ? modelNames : () -> List.of();
        this.mentionSandbox = mentionSandbox;
        this.outputWriter = new PrintWriter(new OutputLogWriter(), false);
        Size initialSize = resolveTerminalSize(terminal);
        this.width = initialSize.getColumns();
        this.height = initialSize.getRows();
        loadHistory();
    }

    static boolean supportsFullScreen(Terminal terminal) {
        if (terminal == null) {
            return false;
        }
        String type = terminal.getType();
        if (Terminal.TYPE_DUMB.equals(type) || Terminal.TYPE_DUMB_COLOR.equals(type)) {
            return false;
        }
        Size size = terminal.getSize();
        return size != null && size.getColumns() >= 20 && size.getRows() >= 8;
    }

    void open() {
        synchronized (renderLock) {
            this.previousAttributes = terminal.enterRawMode();
            terminal.puts(Capability.enter_ca_mode);
            terminal.writer().write(LineReaderImpl.BRACKETED_PASTE_ON);
            terminal.writer().write(MOUSE_TRACKING_ON);
            terminal.flush();

            Size size = resolveTerminalSize(terminal);
            this.width = size.getColumns();
            this.height = size.getRows();
            this.display = new Display(terminal, true);
            this.display.resize(this.height, this.width);
            this.display.clear();
            this.bindingReader = new BindingReader(terminal.reader());
            this.keyMap = buildKeyMap(terminal);
            this.previousWinchHandler = terminal.handle(Terminal.Signal.WINCH, signal -> handleResize());
            if (!(terminal instanceof DumbTerminal)) {
                // Prevent stray Logback / library console output from corrupting the full-screen TUI.
                // JLine's native system terminal writes directly to the PTY file descriptor, not System.out.
                this.previousSystemOut = System.out;
                this.previousSystemErr = System.err;
                PrintStream silent = new PrintStream(OutputStream.nullOutputStream(), false, StandardCharsets.UTF_8);
                System.setOut(silent);
                System.setErr(silent);

                this.shutdownHook = new Thread(this::restoreTerminalOnShutdown, "tau-terminal-restore");
                try {
                    Runtime.getRuntime().addShutdownHook(this.shutdownHook);
                } catch (IllegalStateException ignored) {
                    this.shutdownHook = null;
                }
            }
            renderLocked();
        }
    }

    PrintWriter outputWriter() {
        return outputWriter;
    }

    boolean isToolPaneOpen() {
        synchronized (renderLock) {
            return toolPaneOpen;
        }
    }

    int toolCallCount() {
        synchronized (renderLock) {
            return toolCallCount;
        }
    }

    int queuedPromptCount() {
        synchronized (renderLock) {
            return queuedPrompts.size();
        }
    }

    void enqueuePrompt(SubmittedPrompt prompt) {
        if (prompt == null || prompt.expandedLine().trim().isEmpty()) {
            return;
        }
        synchronized (renderLock) {
            queuedPrompts.addLast(prompt);
            renderLocked();
        }
    }

    Optional<SubmittedPrompt> pollQueuedPrompt() {
        synchronized (renderLock) {
            SubmittedPrompt next = queuedPrompts.pollFirst();
            if (next != null) {
                renderLocked();
            }
            return Optional.ofNullable(next);
        }
    }

    List<SubmittedPrompt> clearQueuedPrompts() {
        synchronized (renderLock) {
            if (queuedPrompts.isEmpty()) {
                return List.of();
            }
            List<SubmittedPrompt> removed = new ArrayList<>(queuedPrompts);
            queuedPrompts.clear();
            renderLocked();
            return removed;
        }
    }

    void restoreInputIfEmpty(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        synchronized (renderLock) {
            if (inputBuffer.isEmpty()) {
                inputBuffer.append(text);
                inputCursor = inputBuffer.length();
                renderLocked();
            }
        }
    }

    String currentInputText() {
        synchronized (renderLock) {
            return inputBuffer.toString();
        }
    }

    void setToolPaneOpen(boolean open) {
        synchronized (renderLock) {
            if (this.toolPaneOpen != open) {
                this.toolPaneOpen = open;
                clearSelectionLocked();
                if (inToolSymbolRun) {
                    refreshToolSymbolLineLocked();
                }
                renderLocked();
            }
        }
    }

    void toggleToolPane() {
        synchronized (renderLock) {
            this.toolPaneOpen = !this.toolPaneOpen;
            clearSelectionLocked();
            if (inToolSymbolRun) {
                refreshToolSymbolLineLocked();
            }
            renderLocked();
        }
    }

    void clearToolLog() {
        synchronized (renderLock) {
            toolLog.clear();
            toolCallCount = 0;
            renderLocked();
        }
    }

    void clearOutput() {
        synchronized (renderLock) {
            outputLog.clear();
            toolLog.clear();
            toolCallCount = 0;
            currentToolSymbols.clear();
            inToolSymbolRun = false;
            clearSelectionLocked();
            renderLocked();
        }
    }

    void updateFooter(FooterState footerState) {
        synchronized (renderLock) {
            this.currentFooter = footerState;
            renderLocked();
        }
    }

    void setBusy(boolean busy, String message, FooterState footerState) {
        synchronized (renderLock) {
            this.busy = busy;
            this.busyMessage = message != null ? message : "";
            if (!busy) {
                this.spinnerFrame = 0;
            }
            if (footerState != null) {
                this.currentFooter = footerState;
            }
            renderLocked();
        }
    }

    void advanceSpinnerFrame() {
        synchronized (renderLock) {
            this.spinnerFrame = (this.spinnerFrame + 1) % FooterState.SPINNER_FRAMES.length;
            renderLocked();
        }
    }

    void appendOutputLine(String ansiLine) {
        synchronized (renderLock) {
            finishToolSymbolRunLocked();
            outputLog.append(ansiLine + "\n");
            renderLocked();
        }
    }

    void appendToolLogLine(String ansiLine) {
        synchronized (renderLock) {
            toolLog.append(ansiLine + "\n");
            renderLocked();
        }
    }

    void recordReplayedToolCall(String toolName, String summaryOrName, String formattedArgs, boolean readOnly) {
        synchronized (renderLock) {
            toolCallCount++;
            if (readOnly) {
                appendToolSymbolLocked(AnsiStyle.green("●"));
                if (toolCallCount > 1) {
                    toolLog.append("\n");
                }
                toolLog.append(AnsiStyle.green("● ") + AnsiStyle.cyan(summaryOrName) + "\n");
            } else {
                appendToolSymbolLocked(AnsiStyle.green("▶"));
                if (toolCallCount > 1) {
                    toolLog.append("\n");
                }
                toolLog.append(AnsiStyle.green("▶ ") + AnsiStyle.boldCyan(toolName) + "\n");
            }
            if (formattedArgs != null && !formattedArgs.isBlank() && !"{}".equals(formattedArgs)) {
                toolLog.append("  " + AnsiStyle.gray(formattedArgs) + "\n");
            }
            renderLocked();
        }
    }

    boolean isInToolSymbolRun() {
        synchronized (renderLock) {
            return inToolSymbolRun;
        }
    }

    void ensureSingleBlankLine() {
        synchronized (renderLock) {
            finishToolSymbolRunLocked();
            outputLog.ensureSingleBlankLine();
            renderLocked();
        }
    }

    void finishToolSymbolRun() {
        synchronized (renderLock) {
            if (inToolSymbolRun) {
                finishToolSymbolRunLocked();
                renderLocked();
            }
        }
    }

    /**
     * Returns a {@link ToolExecutionListener} that keeps compact green symbols ({@code ●} / {@code ▶})
     * on a single line in the main conversation viewport and routes all tool call and execution details
     * into the right-side tool pane.
     */
    ToolExecutionListener createToolExecutionListener() {
        return new ToolExecutionListener() {
            @Override
            public void onAssistantTextStart() {
                synchronized (renderLock) {
                    boolean followedToolSymbols = inToolSymbolRun;
                    finishToolSymbolRunLocked();
                    if (followedToolSymbols) {
                        outputLog.ensureSingleBlankLine();
                    }
                    if (busy) {
                        busyMessage = "responding...";
                    }
                    refreshFooterFromSupplierLocked();
                    renderLocked();
                }
            }

            @Override
            public void onReadOnlyToolStart(String toolName, String summary, String formattedArgs) {
                synchronized (renderLock) {
                    toolCallCount++;
                    appendToolSymbolLocked(AnsiStyle.green("●"));
                    if (toolCallCount > 1) {
                        toolLog.append("\n");
                    }
                    toolLog.append(AnsiStyle.green("● ") + AnsiStyle.cyan(summary) + "\n");
                    if (formattedArgs != null && !formattedArgs.isBlank() && !"{}".equals(formattedArgs)) {
                        toolLog.append("  " + AnsiStyle.gray(formattedArgs) + "\n");
                    }
                    if (busy) {
                        busyMessage = "running " + toolName + "...";
                    }
                    refreshFooterFromSupplierLocked();
                    renderLocked();
                }
            }

            @Override
            public void onMutatingToolCall(String toolName, String formattedArgs) {
                synchronized (renderLock) {
                    toolCallCount++;
                    if (toolCallCount > 1) {
                        toolLog.append("\n");
                    }
                    toolLog.append(AnsiStyle.green("▶ ") + AnsiStyle.boldCyan(toolName) + "\n");
                    if (formattedArgs != null && !formattedArgs.isBlank() && !"{}".equals(formattedArgs)) {
                        toolLog.append("  " + AnsiStyle.dim(formattedArgs) + "\n");
                    }
                    if (busy) {
                        busyMessage = "tool: " + toolName + "...";
                    }
                    refreshFooterFromSupplierLocked();
                    renderLocked();
                }
            }

            @Override
            public void onToolApproval(String toolName, ApprovalStatus status) {
                synchronized (renderLock) {
                    switch (status) {
                        case AUTO_APPROVED -> toolLog.append(AnsiStyle.dim("  (auto-approved)") + "\n");
                        case SESSION_APPROVED -> toolLog.append(AnsiStyle.dim("  (auto-approved for this session)") + "\n");
                        case USER_APPROVED -> toolLog.append(AnsiStyle.green("  (approved)") + "\n");
                        case USER_DECLINED -> {
                            // Logged in onToolDeclined
                        }
                    }
                    renderLocked();
                }
            }

            @Override
            public void onToolExecuting(String toolName) {
                synchronized (renderLock) {
                    appendToolSymbolLocked(AnsiStyle.green("▶"));
                    toolLog.append(AnsiStyle.green("  ● Executing " + toolName + "...") + "\n");
                    if (busy) {
                        busyMessage = "executing " + toolName + "...";
                    }
                    refreshFooterFromSupplierLocked();
                    renderLocked();
                }
            }

            @Override
            public void onToolOutputStream(String toolName, String chunk) {
                synchronized (renderLock) {
                    // Streamed bash output goes to the tool pane so the main transcript stays compact.
                    toolLog.append(AnsiStyle.dim(chunk));
                    renderLocked();
                }
            }

            @Override
            public void onToolCompleted(String toolName, boolean readOnly, String resultSummary, boolean error) {
                synchronized (renderLock) {
                    String msg = resultSummary != null && !resultSummary.isBlank()
                            ? resultSummary
                            : (error ? "failed" : "done");
                    if (error) {
                        toolLog.append(AnsiStyle.red("  ✗ " + msg) + "\n");
                    } else {
                        toolLog.append(AnsiStyle.green("  ✓ ") + AnsiStyle.gray(msg) + "\n");
                    }
                    if (busy) {
                        busyMessage = "thinking...";
                    }
                    refreshFooterFromSupplierLocked();
                    renderLocked();
                }
            }

            @Override
            public void onToolDeclined(String toolName) {
                synchronized (renderLock) {
                    appendToolSymbolLocked(AnsiStyle.yellow("✗"));
                    toolLog.append(AnsiStyle.yellow("  ✗ User declined " + toolName + ".") + "\n");
                    if (busy) {
                        busyMessage = "thinking...";
                    }
                    refreshFooterFromSupplierLocked();
                    renderLocked();
                }
            }

            @Override
            public void onTurnFinished() {
                synchronized (renderLock) {
                    finishToolSymbolRunLocked();
                    refreshFooterFromSupplierLocked();
                    renderLocked();
                }
            }
        };
    }

    /**
     * Requests synchronous tool approval from a background turn worker thread by handing off
     * the interactive prompt to the UI thread running {@link #runBusyTurn}.
     */
    ApprovalDecision requestApprovalFromWorker(String toolName) {
        CompletableFuture<ApprovalDecision> future = new CompletableFuture<>();
        pendingApproval.set(new PendingApproval(toolName, future));
        return future.join();
    }

    /**
     * Convenience overload for non-cancellable busy tasks.
     */
    BusyTurnResult runBusyTurn(Runnable turnTask, Supplier<FooterState> footerSupplier) {
        return runBusyTurn(cancelSignal -> turnTask.run(), footerSupplier);
    }

    /**
     * Executes a turn task on a virtual thread while the UI thread keeps the input box live for
     * typing and queueing prompts, animates the footer thinking spinner, updates live context %,
     * services scrolling and {@code Ctrl+T}, handles {@code Esc} cancellation, supports immediate
     * queued-message sending ({@code Tab} / {@code Alt+Enter}) after slash-command completion,
     * and processes approval prompts.
     */
    BusyTurnResult runBusyTurn(Consumer<BooleanSupplier> turnTask, Supplier<FooterState> footerSupplier) {
        AtomicBoolean cancelSignal = new AtomicBoolean(false);
        AtomicBoolean immediateSendRequested = new AtomicBoolean(false);
        CompletableFuture<Void> turnDone = new CompletableFuture<>();

        this.activeFooterSupplier = footerSupplier;
        synchronized (renderLock) {
            this.activeCancelSignal = cancelSignal;
            this.currentFooter = footerSupplier.get();
            renderLocked();
        }

        Thread.ofVirtual().name("tau-turn").start(() -> {
            try {
                turnTask.accept(cancelSignal::get);
                turnDone.complete(null);
            } catch (Throwable ex) {
                turnDone.completeExceptionally(ex);
            }
        });

        long lastSpinnerTick = System.nanoTime();
        NonBlockingReader reader = terminal.reader();
        try {
            while (!turnDone.isDone()) {
                PendingApproval approval = pendingApproval.getAndSet(null);
                if (approval != null) {
                    ApprovalDecision decision = promptApproval(approval.toolName(), footerSupplier);
                    approval.future().complete(decision);
                    lastSpinnerTick = System.nanoTime();
                    continue;
                }

                boolean waitedForIo = false;
                if (reader != null && bindingReader != null) {
                    try {
                        int peeked = reader.peek(40L);
                        waitedForIo = true;
                        if (peeked >= 0) {
                            InputAction action = bindingReader.readBinding(keyMap);
                            if (action != null) {
                                handleBusyAction(action, footerSupplier, cancelSignal, immediateSendRequested);
                            }
                        } else if (peeked == NonBlockingReader.EOF) {
                            waitedForIo = false;
                        }
                    } catch (IOException | java.io.IOError ignored) {
                        waitedForIo = false;
                    }
                }

                if (!waitedForIo) {
                    try {
                        turnDone.get(30L, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException ignored) {
                        // Continue loop for spinner / approval / completion
                    } catch (Exception ignored) {
                        break;
                    }
                }

                long now = System.nanoTime();
                if (now - lastSpinnerTick >= SPINNER_INTERVAL_NANOS) {
                    lastSpinnerTick = now;
                    synchronized (renderLock) {
                        this.spinnerFrame = (this.spinnerFrame + 1) % FooterState.SPINNER_FRAMES.length;
                        this.currentFooter = footerSupplier.get();
                        renderLocked();
                    }
                }
            }
        } finally {
            PendingApproval dangling = pendingApproval.getAndSet(null);
            if (dangling != null) {
                dangling.future().complete(ApprovalDecision.NO);
            }
            synchronized (renderLock) {
                this.activeCancelSignal = null;
                this.currentFooter = footerSupplier.get();
                renderLocked();
            }
            this.activeFooterSupplier = null;
        }

        if (immediateSendRequested.get()) {
            return BusyTurnResult.SEND_QUEUED_NOW;
        }
        return cancelSignal.get() ? BusyTurnResult.CANCELLED : BusyTurnResult.COMPLETED;
    }

    private void handleBusyAction(
            InputAction action,
            Supplier<FooterState> footerSupplier,
            AtomicBoolean cancelSignal,
            AtomicBoolean immediateSendRequested) {
        MouseEvent mouseEvent = readMouseEventIfApplicable(action);
        synchronized (renderLock) {
            this.currentFooter = footerSupplier.get();
            if (action != InputAction.MOUSE_SGR && action != InputAction.MOUSE_X10) {
                copiedNotice = "";
                if (action != InputAction.INTERRUPT) {
                    textSelection = null;
                }
            }
            switch (action) {
                case SELF_INSERT -> {
                    String binding = bindingReader.getLastBinding();
                    if (binding != null && !binding.isEmpty()) {
                        insertAtCursorLocked(binding);
                    }
                }
                case BRACKETED_PASTE -> {
                    String raw = bindingReader.readStringUntil(LineReaderImpl.BRACKETED_PASTE_END);
                    if (raw != null && !raw.isEmpty()) {
                        PasteStore.CompactionResult result =
                                pasteStore.compact(raw, inputBuffer.toString());
                        insertAtCursorLocked(result.displayText());
                    }
                }
                case ENTER -> enqueueCurrentInputLocked();
                case SEND_NOW -> {
                    boolean completedWord = tryCompleteSlashCommandLocked();
                    if (!completedWord && !inputBuffer.toString().trim().isEmpty()) {
                        enqueueCurrentInputLocked();
                    }
                    if (!completedWord && !queuedPrompts.isEmpty()) {
                        immediateSendRequested.set(true);
                        cancelSignal.set(true);
                        busyMessage = "sending queued...";
                    }
                }
                case ESCAPE -> {
                    cancelSignal.set(true);
                    busyMessage = "cancelling...";
                }
                case INTERRUPT -> {
                    if (copyActiveSelectionLocked()) {
                        break;
                    }
                    if (inputBuffer.length() > 0) {
                        clearInputLocked();
                    } else {
                        cancelSignal.set(true);
                        busyMessage = "cancelling...";
                    }
                }
                case BACKSPACE -> handleBackspaceLocked();
                case DELETE -> handleDeleteForwardLocked();
                case EOF_OR_DELETE -> {
                    if (!inputBuffer.isEmpty()) {
                        handleDeleteForwardLocked();
                    }
                }
                case LEFT -> {
                    if (inputCursor > 0) {
                        inputCursor--;
                    }
                }
                case RIGHT -> {
                    if (inputCursor < inputBuffer.length()) {
                        inputCursor++;
                    }
                }
                case WORD_LEFT -> moveWordLeftLocked();
                case WORD_RIGHT -> moveWordRightLocked();
                case HOME -> inputCursor = 0;
                case END -> inputCursor = inputBuffer.length();
                case KILL_TO_END -> inputBuffer.delete(inputCursor, inputBuffer.length());
                case KILL_LINE -> clearInputLocked();
                case DELETE_WORD_BACKWARD -> deleteWordBackwardLocked();
                case HISTORY_UP -> historyUpLocked();
                case HISTORY_DOWN -> historyDownLocked();
                case TOGGLE_TOOL_PANE -> {
                    toolPaneOpen = !toolPaneOpen;
                    clearSelectionLocked();
                    if (inToolSymbolRun) {
                        refreshToolSymbolLineLocked();
                    }
                }
                case MOUSE_SGR, MOUSE_X10 -> handleMouseEventLocked(mouseEvent);
                case PAGE_UP, PAGE_DOWN, SCROLL_LINE_UP, SCROLL_LINE_DOWN,
                        SCROLL_STEP_UP, SCROLL_STEP_DOWN, SCROLL_TOP, SCROLL_BOTTOM,
                        SCROLL_PAGE_UP_TOOLS, SCROLL_PAGE_DOWN_TOOLS ->
                        handleScrollActionLocked(action);
                case REDRAW -> {
                    if (display != null) {
                        display.clear();
                    }
                }
                case NOOP -> {
                    // Ignore unbound sequences
                }
            }
            renderLocked();
        }
    }

    /**
     * Tries to use this key press as completion on the word under the cursor: slash commands,
     * model names after {@code /model}, or {@code @path} file mentions. Tab cycles through
     * several matches on repeat. Must be called with {@code renderLock} held.
     *
     * @return true when a completion was applied (the key press was consumed), false when the
     *     caller should keep its default key behavior
     */
    private boolean tryCompleteSlashCommandLocked() {
        String buffer = inputBuffer.toString();
        Optional<SlashCommandCompletion.Completion> found =
                SlashCommandCompletion.find(buffer, inputCursor, modelNames);
        if (found.isEmpty()) {
            found = PathMentionCompletion.find(buffer, inputCursor, mentionSandbox);
        }
        if (found.isEmpty()) {
            resetSlashCompletionLocked();
            return false;
        }
        boolean midCycle =
                completionCandidates != null
                        && completionBuffer != null
                        && completionBuffer.equals(buffer);
        if (!midCycle) {
            completionCandidates = found.get().candidates();
            completionIndex = -1;
        }
        if (completionCandidates.isEmpty()) {
            resetSlashCompletionLocked();
            return false;
        }
        completionIndex = (completionIndex + 1) % completionCandidates.size();
        String next = completionCandidates.get(completionIndex);
        int wordStart = found.get().wordStart();
        int wordEnd = found.get().wordEnd();
        if (next.equals(buffer.substring(wordStart, wordEnd))) {
            // Word already fully completed; let the key press do its normal thing (send now).
            resetSlashCompletionLocked();
            return false;
        }
        inputBuffer.replace(wordStart, wordEnd, next);
        inputCursor = wordStart + next.length();
        completionBuffer = inputBuffer.toString();
        return true;
    }

    private void resetSlashCompletionLocked() {
        completionCandidates = null;
        completionIndex = -1;
        completionBuffer = null;
    }

    private void enqueueCurrentInputLocked() {
        String displayLine = inputBuffer.toString();
        if (displayLine.trim().isEmpty()) {
            return;
        }
        String expandedLine = pasteStore.expand(displayLine);
        clearInputLocked();
        recordHistory(displayLine);
        queuedPrompts.addLast(new SubmittedPrompt(displayLine, expandedLine));
    }

    Optional<SubmittedPrompt> readPrompt(Supplier<FooterState> footerSupplier) {
        synchronized (renderLock) {
            this.busy = false;
            this.busyMessage = "";
            this.spinnerFrame = 0;
            this.approvalPrompt = null;
            this.currentFooter = footerSupplier.get();
            renderLocked();
        }

        while (true) {
            InputAction action = bindingReader.readBinding(keyMap);
            if (action == null) {
                return Optional.empty();
            }
            MouseEvent mouseEvent = readMouseEventIfApplicable(action);

            synchronized (renderLock) {
                this.currentFooter = footerSupplier.get();
                boolean isMouse = action == InputAction.MOUSE_SGR || action == InputAction.MOUSE_X10;
                boolean isEofExit = action == InputAction.EOF_OR_DELETE && inputBuffer.isEmpty();
                if (!isMouse && !isEofExit) {
                    copiedNotice = "";
                    if (action != InputAction.INTERRUPT && action != InputAction.ESCAPE) {
                        textSelection = null;
                    }
                }
                switch (action) {
                    case SELF_INSERT -> {
                        String binding = bindingReader.getLastBinding();
                        if (binding != null && !binding.isEmpty()) {
                            insertAtCursorLocked(binding);
                            outputLog.scrollToBottom();
                        }
                    }
                    case BRACKETED_PASTE -> {
                        String raw = bindingReader.readStringUntil(LineReaderImpl.BRACKETED_PASTE_END);
                        if (raw != null && !raw.isEmpty()) {
                            PasteStore.CompactionResult result =
                                    pasteStore.compact(raw, inputBuffer.toString());
                            insertAtCursorLocked(result.displayText());
                            outputLog.scrollToBottom();
                        }
                    }
                    case ENTER, SEND_NOW -> {
                        if (action == InputAction.SEND_NOW && tryCompleteSlashCommandLocked()) {
                            break;
                        }
                        if (action == InputAction.SEND_NOW && inputBuffer.toString().trim().isEmpty()) {
                            if (!queuedPrompts.isEmpty()) {
                                SubmittedPrompt next = queuedPrompts.pollFirst();
                                renderLocked();
                                return Optional.of(next);
                            }
                            break;
                        }
                        String displayLine = inputBuffer.toString();
                        String expandedLine = pasteStore.expand(displayLine);
                        clearInputLocked();
                        if (!displayLine.trim().isEmpty()) {
                            recordHistory(displayLine);
                        }
                        outputLog.scrollToBottom();
                        renderLocked();
                        return Optional.of(new SubmittedPrompt(displayLine, expandedLine));
                    }
                    case ESCAPE -> {
                        if (textSelection != null && textSelection.active()) {
                            clearSelectionLocked();
                        } else if (inputBuffer.length() > 0) {
                            clearInputLocked();
                        }
                    }
                    case BACKSPACE -> handleBackspaceLocked();
                    case DELETE -> handleDeleteForwardLocked();
                    case LEFT -> {
                        if (inputCursor > 0) {
                            inputCursor--;
                        }
                    }
                    case RIGHT -> {
                        if (inputCursor < inputBuffer.length()) {
                            inputCursor++;
                        }
                    }
                    case WORD_LEFT -> moveWordLeftLocked();
                    case WORD_RIGHT -> moveWordRightLocked();
                    case HOME -> inputCursor = 0;
                    case END -> inputCursor = inputBuffer.length();
                    case KILL_TO_END -> inputBuffer.delete(inputCursor, inputBuffer.length());
                    case KILL_LINE -> clearInputLocked();
                    case DELETE_WORD_BACKWARD -> deleteWordBackwardLocked();
                    case HISTORY_UP -> historyUpLocked();
                    case HISTORY_DOWN -> historyDownLocked();
                    case PAGE_UP, PAGE_DOWN, SCROLL_LINE_UP, SCROLL_LINE_DOWN,
                            SCROLL_STEP_UP, SCROLL_STEP_DOWN, SCROLL_TOP, SCROLL_BOTTOM,
                            SCROLL_PAGE_UP_TOOLS, SCROLL_PAGE_DOWN_TOOLS ->
                            handleScrollActionLocked(action);
                    case TOGGLE_TOOL_PANE -> {
                        toolPaneOpen = !toolPaneOpen;
                        clearSelectionLocked();
                        if (inToolSymbolRun) {
                            refreshToolSymbolLineLocked();
                        }
                    }
                    case MOUSE_SGR, MOUSE_X10 -> handleMouseEventLocked(mouseEvent);
                    case INTERRUPT -> {
                        if (copyActiveSelectionLocked()) {
                            break;
                        }
                        if (inputBuffer.length() > 0) {
                            clearInputLocked();
                        } else {
                            finishToolSymbolRunLocked();
                            outputLog.append(AnsiStyle.gray("(interrupted - type /exit or press Ctrl+D to quit)") + "\n");
                            outputLog.scrollToBottom();
                        }
                    }
                    case EOF_OR_DELETE -> {
                        if (inputBuffer.isEmpty()) {
                            return Optional.empty();
                        }
                        handleDeleteForwardLocked();
                    }
                    case REDRAW -> {
                        if (display != null) {
                            display.clear();
                        }
                    }
                    case NOOP -> {
                        // Ignore unbound control/escape sequences
                    }
                }
                renderLocked();
            }
        }
    }

    ApprovalDecision promptApproval(String toolName, Supplier<FooterState> footerSupplier) {
        drainPendingRawInput();
        synchronized (renderLock) {
            this.approvalPrompt = " Allow " + toolName + "? [y]es / [n]o / [a]lways (Ctrl+T details, Esc cancel): ";
            this.approvalBuffer.setLength(0);
            this.currentFooter = footerSupplier.get();
            outputLog.scrollToBottom();
            renderLocked();
        }

        try {
            while (true) {
                InputAction action = bindingReader.readBinding(keyMap);
                if (action == null) {
                    return ApprovalDecision.NO;
                }
                MouseEvent mouseEvent = readMouseEventIfApplicable(action);
                synchronized (renderLock) {
                    this.currentFooter = footerSupplier.get();
                    if (action != InputAction.MOUSE_SGR && action != InputAction.MOUSE_X10) {
                        copiedNotice = "";
                        if (action != InputAction.INTERRUPT) {
                            textSelection = null;
                        }
                    }
                    switch (action) {
                        case SELF_INSERT -> {
                            String binding = bindingReader.getLastBinding();
                            if (binding != null && !binding.isEmpty()) {
                                approvalBuffer.append(binding);
                            }
                        }
                        case BACKSPACE -> {
                            if (approvalBuffer.length() > 0) {
                                approvalBuffer.deleteCharAt(approvalBuffer.length() - 1);
                            }
                        }
                        case KILL_LINE -> approvalBuffer.setLength(0);
                        case ENTER -> {
                            String rawAnswer = approvalBuffer.toString();
                            approvalBuffer.setLength(0);
                            Optional<ApprovalDecision> parsed = TauReplRunner.tryParseApproval(rawAnswer);
                            if (parsed.isPresent()) {
                                return parsed.get();
                            }
                            if (!rawAnswer.trim().isEmpty()) {
                                finishToolSymbolRunLocked();
                                outputLog.append(AnsiStyle.gray("  Please enter [y]es, [n]o, or [a]lways.") + "\n");
                                outputLog.scrollToBottom();
                            }
                        }
                        case ESCAPE -> {
                            if (activeCancelSignal != null) {
                                activeCancelSignal.set(true);
                            }
                            return ApprovalDecision.NO;
                        }
                        case TOGGLE_TOOL_PANE -> {
                            toolPaneOpen = !toolPaneOpen;
                            clearSelectionLocked();
                            if (inToolSymbolRun) {
                                refreshToolSymbolLineLocked();
                            }
                        }
                        case MOUSE_SGR, MOUSE_X10 -> handleMouseEventLocked(mouseEvent);
                        case PAGE_UP, PAGE_DOWN, SCROLL_LINE_UP, SCROLL_LINE_DOWN,
                                SCROLL_STEP_UP, SCROLL_STEP_DOWN, SCROLL_TOP, SCROLL_BOTTOM,
                                SCROLL_PAGE_UP_TOOLS, SCROLL_PAGE_DOWN_TOOLS ->
                                handleScrollActionLocked(action);
                        case INTERRUPT -> {
                            if (copyActiveSelectionLocked()) {
                                break;
                            }
                            if (activeCancelSignal != null) {
                                activeCancelSignal.set(true);
                            }
                            return ApprovalDecision.NO;
                        }
                        case EOF_OR_DELETE -> {
                            if (activeCancelSignal != null) {
                                activeCancelSignal.set(true);
                            }
                            return ApprovalDecision.NO;
                        }
                        case REDRAW -> {
                            if (display != null) {
                                display.clear();
                            }
                        }
                        default -> {
                            // Ignore navigation keys while prompting for approval
                        }
                    }
                    renderLocked();
                }
            }
        } finally {
            synchronized (renderLock) {
                this.approvalPrompt = null;
                this.approvalBuffer.setLength(0);
                renderLocked();
            }
        }
    }

    PaneLayout computePaneLayout(int safeWidth) {
        if (!toolPaneOpen || safeWidth < MIN_SPLIT_WIDTH) {
            return new PaneLayout(safeWidth, safeWidth, 0, false);
        }
        int dividerWidth = 1;
        int targetToolWidth =
                Math.max(MIN_TOOL_PANE_WIDTH, Math.min(MAX_TOOL_PANE_WIDTH, (safeWidth * 38) / 100));
        int maxToolWidth = Math.max(12, safeWidth - dividerWidth - MIN_MAIN_PANE_WIDTH);
        int toolWidth = Math.min(targetToolWidth, maxToolWidth);
        int mainWidth = safeWidth - dividerWidth - toolWidth;
        return new PaneLayout(safeWidth, mainWidth, toolWidth, true);
    }

    ScreenFrame composeFrame(int frameWidth, int frameHeight, FooterState footerState) {
        synchronized (renderLock) {
            int safeWidth = Math.max(20, frameWidth);
            int safeHeight = Math.max(6, frameHeight);
            FooterState baseFooter = footerState != null ? footerState : currentFooter;
            FooterState footer = decorateFooterLocked(baseFooter);

            List<AttributedString> footerLines = footer.renderFooter(safeWidth);
            int footerRows = footerLines.size();
            int maxInputRows = Math.max(1, Math.min(MAX_INPUT_ROWS, safeHeight - footerRows - 3));
            RenderedInput renderedInput = renderInputLocked(safeWidth, maxInputRows);
            int inputRows = renderedInput.lines().size();
            int outputRows = Math.max(1, safeHeight - footerRows - 2 - inputRows);

            PaneLayout layout = computePaneLayout(safeWidth);
            if (inToolSymbolRun) {
                refreshToolSymbolLineLocked(layout.mainWidth());
            }
            List<AttributedString> mainViewport = renderLogViewport(outputLog, layout.mainWidth(), outputRows);
            int mainScrollOffset = outputLog.scrollOffset();
            String queueBadge = formatQueueBadgeLocked();

            List<AttributedString> screen = new ArrayList<>(safeHeight);
            if (!layout.splitActive()) {
                screen.addAll(mainViewport);
                screen.add(buildTopSeparatorLine(
                        safeWidth, mainScrollOffset, toolCallCount, queueBadge, copiedNotice));
            } else {
                List<AttributedString> toolPaneLines = renderToolPaneLocked(layout.toolWidth(), outputRows);
                int toolScrollOffset = toolLog.scrollOffset();
                for (int r = 0; r < outputRows; r++) {
                    AttributedString left = r < mainViewport.size() ? mainViewport.get(r) : AttributedString.EMPTY;
                    AttributedString right = r < toolPaneLines.size() ? toolPaneLines.get(r) : AttributedString.EMPTY;
                    screen.add(composeSplitRow(left, layout.mainWidth(), right, layout.toolWidth()));
                }
                screen.add(buildSplitSeparatorLine(
                        layout.mainWidth(),
                        mainScrollOffset,
                        queueBadge,
                        copiedNotice,
                        layout.toolWidth(),
                        toolScrollOffset));
            }

            screen.addAll(renderedInput.lines());
            screen.add(buildSeparatorLine(safeWidth, 0));
            screen.addAll(footerLines);

            this.lastRenderedFrame = List.copyOf(screen);
            if (textSelection != null && textSelection.active()) {
                applySelectionHighlight(screen, textSelection);
            }

            int cursorRow = Math.min(safeHeight - 1, outputRows + 1 + renderedInput.cursorRow());
            int cursorCol = Math.min(safeWidth - 1, Math.max(0, renderedInput.cursorCol()));
            return new ScreenFrame(screen, cursorRow, cursorCol);
        }
    }

    private FooterState decorateFooterLocked(FooterState baseFooter) {
        if (baseFooter == null) {
            return null;
        }
        if (approvalPrompt != null) {
            return baseFooter.withActivityStatus("awaiting approval (Esc cancel)");
        }
        if (busy) {
            return baseFooter.withActivityStatus(FooterState.formatActivityStatus(busyMessage, spinnerFrame));
        }
        return baseFooter;
    }

    private String formatQueueBadgeLocked() {
        int count = queuedPrompts.size();
        if (count == 0) {
            return "";
        }
        if (count == 1) {
            String preview = queuedPrompts.peekFirst().displayLine().replaceAll("\\s+", " ").trim();
            if (preview.length() > 24) {
                preview = preview.substring(0, 21) + "...";
            }
            return " 1 queued: \"" + preview + "\" (Tab send now) ";
        }
        return " " + count + " queued (Tab send now) ";
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (renderLock) {
            if (shutdownHook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException ignored) {
                    // JVM already shutting down
                }
                shutdownHook = null;
            }
            if (previousWinchHandler != null) {
                terminal.handle(Terminal.Signal.WINCH, previousWinchHandler);
                previousWinchHandler = null;
            }
            restoreTerminalLocked();
        }
    }

    private void restoreTerminalOnShutdown() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (renderLock) {
            restoreTerminalLocked();
        }
    }

    private void restoreTerminalLocked() {
        terminal.writer().write(MOUSE_TRACKING_OFF);
        terminal.writer().write(LineReaderImpl.BRACKETED_PASTE_OFF);
        terminal.puts(Capability.exit_ca_mode);
        if (previousAttributes != null) {
            terminal.setAttributes(previousAttributes);
        }
        terminal.flush();
        if (previousSystemOut != null) {
            System.setOut(previousSystemOut);
            previousSystemOut = null;
        }
        if (previousSystemErr != null) {
            System.setErr(previousSystemErr);
            previousSystemErr = null;
        }
    }

    private void handleResize() {
        synchronized (renderLock) {
            if (closed.get() || display == null) {
                return;
            }
            Size size = resolveTerminalSize(terminal);
            this.width = size.getColumns();
            this.height = size.getRows();
            clearSelectionLocked();
            if (inToolSymbolRun) {
                refreshToolSymbolLineLocked();
            }
            this.display.resize(this.height, this.width);
            this.display.clear();
            renderLocked();
        }
    }

    private void refreshFooterFromSupplierLocked() {
        Supplier<FooterState> supplier = this.activeFooterSupplier;
        if (supplier != null) {
            this.currentFooter = supplier.get();
        }
    }

    private void renderLocked() {
        if (display == null || closed.get()) {
            return;
        }
        ScreenFrame frame = composeFrame(width, height, currentFooter);
        Size size = new Size(width, height);
        display.update(frame.lines(), size.cursorPos(frame.cursorRow(), frame.cursorCol()));
    }

    private int currentOutputRowsLocked() {
        int safeWidth = Math.max(20, width);
        int safeHeight = Math.max(6, height);
        FooterState footer = decorateFooterLocked(currentFooter);
        int footerRows = footer != null ? footer.renderFooter(safeWidth).size() : 1;
        int maxInputRows = Math.max(1, Math.min(MAX_INPUT_ROWS, safeHeight - footerRows - 3));
        int inputRows = renderInputLocked(safeWidth, maxInputRows).lines().size();
        return Math.max(1, safeHeight - footerRows - 2 - inputRows);
    }

    private static int toolPaneHeaderRows(int outputRows) {
        if (outputRows >= 3) {
            return 2;
        }
        if (outputRows >= 2) {
            return 1;
        }
        return 0;
    }

    private static int toolPaneBodyRows(int outputRows) {
        return Math.max(1, outputRows - toolPaneHeaderRows(outputRows));
    }

    private static int toolPaneContentWidth(int toolWidth) {
        return Math.max(1, toolWidth - 1);
    }

    private void appendToolSymbolLocked(String styledSymbol) {
        currentToolSymbols.add(styledSymbol);
        inToolSymbolRun = true;
        refreshToolSymbolLineLocked();
    }

    private void refreshToolSymbolLineLocked() {
        int mainWidth = computePaneLayout(Math.max(20, width)).mainWidth();
        refreshToolSymbolLineLocked(mainWidth);
    }

    private void refreshToolSymbolLineLocked(int maxCols) {
        outputLog.replaceCurrentLine(formatSingleLineSymbols(currentToolSymbols, Math.max(1, maxCols)));
    }

    static String formatSingleLineSymbols(List<String> symbols, int maxCols) {
        if (symbols == null || symbols.isEmpty()) {
            return "";
        }
        int count = symbols.size();
        int fullWidth = (count * 2) - 1;
        if (fullWidth <= maxCols) {
            return String.join(" ", symbols);
        }
        // Condense leading overflow into "+N " so symbols strictly remain on a single line.
        for (int visible = count - 1; visible >= 1; visible--) {
            int hidden = count - visible;
            String prefix = "+" + hidden + " ";
            int needed = prefix.length() + (visible * 2) - 1;
            if (needed <= maxCols) {
                StringBuilder sb = new StringBuilder();
                sb.append(AnsiStyle.gray(prefix));
                for (int i = count - visible; i < count; i++) {
                    if (i > count - visible) {
                        sb.append(' ');
                    }
                    sb.append(symbols.get(i));
                }
                return sb.toString();
            }
        }
        return AnsiStyle.gray("+" + count);
    }

    private void finishToolSymbolRunLocked() {
        if (inToolSymbolRun) {
            refreshToolSymbolLineLocked();
            outputLog.append("\n");
            currentToolSymbols.clear();
            inToolSymbolRun = false;
        }
    }

    private void handleScrollActionLocked(InputAction action) {
        int safeWidth = Math.max(20, width);
        PaneLayout layout = computePaneLayout(safeWidth);
        int outputRows = currentOutputRowsLocked();
        int halfPage = Math.max(1, outputRows / 2);

        switch (action) {
            case PAGE_UP -> outputLog.scrollUp(halfPage, layout.mainWidth(), outputRows);
            case PAGE_DOWN -> outputLog.scrollDown(halfPage);
            case SCROLL_LINE_UP -> outputLog.scrollUp(1, layout.mainWidth(), outputRows);
            case SCROLL_LINE_DOWN -> outputLog.scrollDown(1);
            case SCROLL_STEP_UP -> outputLog.scrollUp(KEY_STEP_SCROLL_LINES, layout.mainWidth(), outputRows);
            case SCROLL_STEP_DOWN -> outputLog.scrollDown(KEY_STEP_SCROLL_LINES);
            case SCROLL_TOP -> outputLog.scrollToTop(layout.mainWidth(), outputRows);
            case SCROLL_BOTTOM -> outputLog.scrollToBottom();
            case SCROLL_PAGE_UP_TOOLS -> {
                if (layout.splitActive()) {
                    int bodyRows = toolPaneBodyRows(outputRows);
                    toolLog.scrollUp(Math.max(1, bodyRows / 2), toolPaneContentWidth(layout.toolWidth()), bodyRows);
                } else {
                    outputLog.scrollUp(halfPage, layout.mainWidth(), outputRows);
                }
            }
            case SCROLL_PAGE_DOWN_TOOLS -> {
                if (layout.splitActive()) {
                    int bodyRows = toolPaneBodyRows(outputRows);
                    toolLog.scrollDown(Math.max(1, bodyRows / 2));
                } else {
                    outputLog.scrollDown(halfPage);
                }
            }
            default -> {
                // Not a scroll action
            }
        }
    }

    private MouseEvent readMouseEventIfApplicable(InputAction action) {
        if (action == InputAction.MOUSE_SGR) {
            return readSgrMouseEvent();
        }
        if (action == InputAction.MOUSE_X10) {
            return readX10MouseEvent();
        }
        return null;
    }

    private MouseEvent readSgrMouseEvent() {
        StringBuilder buf = new StringBuilder(16);
        boolean release = false;
        boolean terminated = false;
        for (int i = 0; i < 32; i++) {
            int ch = bindingReader.readCharacter();
            if (ch == -1) {
                return null;
            }
            if (ch == 'M' || ch == 'm') {
                release = (ch == 'm');
                terminated = true;
                break;
            }
            buf.append((char) ch);
        }
        if (!terminated) {
            return null;
        }
        String[] parts = buf.toString().split(";");
        if (parts.length != 3) {
            return null;
        }
        try {
            int button = Integer.parseInt(parts[0]);
            int col = Integer.parseInt(parts[1]);
            int row = Integer.parseInt(parts[2]);
            return new MouseEvent(button, col, row, release);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private MouseEvent readX10MouseEvent() {
        int cb = bindingReader.readCharacter();
        int cx = bindingReader.readCharacter();
        int cy = bindingReader.readCharacter();
        if (cb < 32 || cx < 32 || cy < 32) {
            return null;
        }
        return new MouseEvent(cb - 32, cx - 32, cy - 32, false);
    }

    private void handleMouseEventLocked(MouseEvent event) {
        if (event == null) {
            return;
        }
        int safeWidth = Math.max(20, width);
        int safeHeight = Math.max(6, height);
        PaneLayout layout = computePaneLayout(safeWidth);
        int outputRows = currentOutputRowsLocked();

        if (event.isWheelUp() || event.isWheelDown()) {
            clearSelectionLocked();
            boolean targetToolPane = layout.splitActive() && event.col() > layout.mainWidth() + 1;
            if (targetToolPane) {
                int bodyRows = toolPaneBodyRows(outputRows);
                int contentWidth = toolPaneContentWidth(layout.toolWidth());
                if (event.isWheelUp()) {
                    toolLog.scrollUp(MOUSE_WHEEL_LINES, contentWidth, bodyRows);
                } else {
                    toolLog.scrollDown(MOUSE_WHEEL_LINES);
                }
            } else {
                if (event.isWheelUp()) {
                    outputLog.scrollUp(MOUSE_WHEEL_LINES, layout.mainWidth(), outputRows);
                } else {
                    outputLog.scrollDown(MOUSE_WHEEL_LINES);
                }
            }
            return;
        }

        int frameRows = lastRenderedFrame.isEmpty() ? safeHeight : lastRenderedFrame.size();
        int row = Math.max(0, Math.min(frameRows - 1, event.row() - 1));
        int col = Math.max(0, Math.min(safeWidth - 1, event.col() - 1));

        if (event.isLeftPress()) {
            copiedNotice = "";
            int minCol = 0;
            int maxColExclusive = safeWidth;
            if (layout.splitActive() && row < outputRows) {
                if (col < layout.mainWidth()) {
                    minCol = 0;
                    maxColExclusive = layout.mainWidth();
                } else if (col > layout.mainWidth()) {
                    minCol = layout.mainWidth() + 1;
                    maxColExclusive = safeWidth;
                } else {
                    clearSelectionLocked();
                    return;
                }
            }
            int clampedCol = Math.max(minCol, Math.min(maxColExclusive - 1, col));
            long now = System.nanoTime();
            if (now - lastClickTimeNanos <= DOUBLE_CLICK_WINDOW_NANOS
                    && row == lastClickRow
                    && clampedCol == lastClickCol) {
                clickCount = (clickCount % 3) + 1;
            } else {
                clickCount = 1;
            }
            lastClickTimeNanos = now;
            lastClickRow = row;
            lastClickCol = clampedCol;

            if (clickCount == 2) {
                ensureLastRenderedFrameLocked();
                int[] bounds = findWordBounds(lastRenderedFrame.get(row), clampedCol, minCol, maxColExclusive);
                textSelection = new TextSelection(row, bounds[0], row, bounds[1], minCol, maxColExclusive, false, true);
            } else if (clickCount == 3) {
                ensureLastRenderedFrameLocked();
                int endCol = findLineEndCol(lastRenderedFrame.get(row), minCol, maxColExclusive);
                textSelection = new TextSelection(row, minCol, row, endCol, minCol, maxColExclusive, false, true);
            } else {
                textSelection = new TextSelection(row, clampedCol, row, clampedCol, minCol, maxColExclusive, true, false);
            }
            return;
        }

        if (event.isLeftDrag()) {
            if (textSelection != null && textSelection.dragging()) {
                int clampedCol = Math.max(
                        textSelection.minCol(),
                        Math.min(textSelection.maxColExclusive() - 1, col));
                boolean moved = row != textSelection.anchorRow() || clampedCol != textSelection.anchorCol();
                if (moved) {
                    clickCount = 0;
                    lastClickTimeNanos = 0L;
                }
                boolean nowActive = textSelection.active() || moved;
                textSelection = new TextSelection(
                        textSelection.anchorRow(),
                        textSelection.anchorCol(),
                        row,
                        clampedCol,
                        textSelection.minCol(),
                        textSelection.maxColExclusive(),
                        true,
                        nowActive);
            }
            return;
        }

        if (event.isLeftRelease()) {
            if (textSelection == null) {
                return;
            }
            if (textSelection.dragging()) {
                int clampedCol = Math.max(
                        textSelection.minCol(),
                        Math.min(textSelection.maxColExclusive() - 1, col));
                boolean nowActive = textSelection.active()
                        || row != textSelection.anchorRow()
                        || clampedCol != textSelection.anchorCol();
                textSelection = new TextSelection(
                        textSelection.anchorRow(),
                        textSelection.anchorCol(),
                        row,
                        clampedCol,
                        textSelection.minCol(),
                        textSelection.maxColExclusive(),
                        false,
                        nowActive);
            }
            if (textSelection.active()) {
                copyActiveSelectionLocked(false);
            } else {
                textSelection = null;
            }
        }
    }

    private void clearSelectionLocked() {
        textSelection = null;
        copiedNotice = "";
    }

    private boolean copyActiveSelectionLocked() {
        return copyActiveSelectionLocked(true);
    }

    private boolean copyActiveSelectionLocked(boolean clearAfterCopy) {
        if (textSelection == null || !textSelection.active()) {
            return false;
        }
        ensureLastRenderedFrameLocked();
        String selected = extractSelectedText(lastRenderedFrame, textSelection);
        if (selected.isEmpty()) {
            if (clearAfterCopy) {
                textSelection = null;
            }
            return false;
        }
        clipboardWriter.accept(selected);
        copiedNotice = " ✓ copied ";
        if (clearAfterCopy) {
            textSelection = null;
        }
        return true;
    }

    private void ensureLastRenderedFrameLocked() {
        if (lastRenderedFrame.isEmpty()) {
            composeFrame(width, height, currentFooter);
        }
    }

    private void copyToClipboard(String text) {
        if (text == null || text.isEmpty() || terminal instanceof DumbTerminal) {
            return;
        }
        String encoded = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        try {
            terminal.writer().write("\u001b]52;c;" + encoded + "\u0007");
            terminal.flush();
        } catch (Exception ignored) {
            // Best-effort OSC 52 clipboard write
        }
        Thread.ofVirtual().name("tau-clipboard").start(() -> writeSystemClipboard(text));
    }

    private static void writeSystemClipboard(String text) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        List<List<String>> candidates;
        if (os.contains("mac")) {
            candidates = List.of(List.of("pbcopy"));
        } else if (os.contains("win")) {
            candidates = List.of(List.of("clip"));
        } else {
            candidates = List.of(
                    List.of("wl-copy"),
                    List.of("xclip", "-selection", "clipboard"),
                    List.of("xsel", "--clipboard", "--input"));
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        for (List<String> command : candidates) {
            if (tryPipeToClipboardCommand(command, bytes)) {
                return;
            }
        }
    }

    private static boolean tryPipeToClipboardCommand(List<String> command, byte[] bytes) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).start();
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(bytes);
                stdin.flush();
            }
            boolean finished = process.waitFor(2, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Exception ignored) {
            if (process != null) {
                process.destroyForcibly();
            }
            return false;
        }
    }

    static void applySelectionHighlight(List<AttributedString> screen, TextSelection sel) {
        if (screen == null || screen.isEmpty() || sel == null || !sel.active()) {
            return;
        }
        int startRow = Math.max(0, Math.min(sel.startRow(), screen.size() - 1));
        int endRow = Math.max(startRow, Math.min(sel.endRow(), screen.size() - 1));
        for (int r = startRow; r <= endRow; r++) {
            int fromCol = (r == startRow) ? sel.startCol() : sel.minCol();
            int toCol = (r == endRow) ? sel.endCol() : (sel.maxColExclusive() - 1);
            fromCol = Math.max(sel.minCol(), Math.min(fromCol, sel.maxColExclusive() - 1));
            toCol = Math.max(fromCol, Math.min(toCol, sel.maxColExclusive() - 1));
            screen.set(r, highlightSelectionRow(screen.get(r), fromCol, toCol));
        }
    }

    static AttributedString highlightSelectionRow(AttributedString line, int fromCol, int toColInclusive) {
        if (line == null || toColInclusive < fromCol) {
            return line != null ? line : AttributedString.EMPTY;
        }
        AttributedStringBuilder sb = new AttributedStringBuilder();
        int col = 0;
        int len = line.length();
        for (int i = 0; i < len; ) {
            int cp = Character.codePointAt(line, i);
            int charCount = Character.charCount(cp);
            int charWidth = Math.max(0, WCWidth.wcwidth(cp));
            AttributedStyle style = line.styleAt(i);
            boolean selected = (charWidth > 0)
                    ? (col + charWidth - 1 >= fromCol && col <= toColInclusive)
                    : (col >= fromCol && col <= toColInclusive);
            if (selected) {
                style = style.inverse();
            }
            sb.style(style);
            for (int k = 0; k < charCount; k++) {
                sb.append(line.charAt(i + k));
            }
            col += charWidth;
            i += charCount;
        }
        return sb.toAttributedString();
    }

    static String extractSelectedText(List<AttributedString> frameLines, TextSelection sel) {
        if (frameLines == null || frameLines.isEmpty() || sel == null || !sel.active()) {
            return "";
        }
        int startRow = Math.max(0, Math.min(sel.startRow(), frameLines.size() - 1));
        int endRow = Math.max(startRow, Math.min(sel.endRow(), frameLines.size() - 1));
        StringBuilder out = new StringBuilder();
        for (int r = startRow; r <= endRow; r++) {
            if (r > startRow) {
                out.append('\n');
            }
            AttributedString line = frameLines.get(r);
            int lineCols = line.columnLength();
            int c0 = (r == startRow) ? sel.startCol() : sel.minCol();
            int c1Exclusive = (r == endRow) ? (sel.endCol() + 1) : sel.maxColExclusive();
            c0 = Math.max(sel.minCol(), Math.min(c0, sel.maxColExclusive()));
            c1Exclusive = Math.max(c0, Math.min(c1Exclusive, sel.maxColExclusive()));
            if (c0 >= lineCols || c1Exclusive <= c0) {
                continue;
            }
            int clampedEnd = Math.min(c1Exclusive, lineCols);
            String segment = line.columnSubSequence(c0, clampedEnd).toString();
            if (r < endRow || c1Exclusive >= lineCols || sel.maxColExclusive() < lineCols) {
                segment = stripTrailingSpaces(segment);
            }
            out.append(segment);
        }
        return out.toString();
    }

    private static int[] findWordBounds(AttributedString line, int col, int minCol, int maxColExclusive) {
        if (line == null || line.isEmpty()) {
            return new int[] {col, col};
        }
        int paneEnd = Math.min(maxColExclusive, line.columnLength());
        if (col >= paneEnd) {
            return new int[] {col, col};
        }
        String paneText = line.columnSubSequence(minCol, paneEnd).toString();
        int rel = Math.max(0, Math.min(paneText.length() - 1, col - minCol));
        boolean wordChar = isWordChar(paneText.charAt(rel));
        int left = rel;
        while (left > 0 && isWordChar(paneText.charAt(left - 1)) == wordChar) {
            left--;
        }
        int right = rel;
        while (right + 1 < paneText.length() && isWordChar(paneText.charAt(right + 1)) == wordChar) {
            right++;
        }
        return new int[] {minCol + left, minCol + right};
    }

    private static int findLineEndCol(AttributedString line, int minCol, int maxColExclusive) {
        if (line == null || line.isEmpty()) {
            return minCol;
        }
        int paneEnd = Math.min(maxColExclusive, line.columnLength());
        if (paneEnd <= minCol) {
            return minCol;
        }
        String paneText = stripTrailingSpaces(line.columnSubSequence(minCol, paneEnd).toString());
        if (paneText.isEmpty()) {
            return minCol;
        }
        return Math.min(maxColExclusive - 1, minCol + paneText.length() - 1);
    }

    private static boolean isWordChar(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_' || ch == '-' || ch == '.' || ch == '/';
    }

    private static String stripTrailingSpaces(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == ' ') {
            end--;
        }
        return end == text.length() ? text : text.substring(0, end);
    }

    private static List<AttributedString> renderLogViewport(OutputLog log, int viewportWidth, int viewportRows) {
        List<AttributedString> wrapped = log.wrappedLines(viewportWidth);
        int maxScroll = Math.max(0, wrapped.size() - viewportRows);
        log.clampScroll(maxScroll);
        int scrollOffset = log.scrollOffset();

        List<AttributedString> viewport = new ArrayList<>(viewportRows);
        if (wrapped.size() <= viewportRows) {
            viewport.addAll(wrapped);
            while (viewport.size() < viewportRows) {
                viewport.add(AttributedString.EMPTY);
            }
        } else {
            int end = wrapped.size() - scrollOffset;
            int start = Math.max(0, end - viewportRows);
            for (int i = start; i < end; i++) {
                viewport.add(wrapped.get(i));
            }
        }
        return viewport;
    }

    private List<AttributedString> renderToolPaneLocked(int toolWidth, int outputRows) {
        int headerRows = toolPaneHeaderRows(outputRows);
        int bodyRows = toolPaneBodyRows(outputRows);
        int contentWidth = toolPaneContentWidth(toolWidth);

        List<AttributedString> body = renderLogViewport(toolLog, contentWidth, bodyRows);
        int toolScroll = toolLog.scrollOffset();

        List<AttributedString> result = new ArrayList<>(outputRows);
        if (headerRows >= 1) {
            result.add(buildToolPaneHeader(toolWidth, toolCallCount, toolScroll));
        }
        if (headerRows >= 2) {
            result.add(new AttributedString("─".repeat(toolWidth), SEPARATOR_STYLE));
        }
        if (toolLog.isEmpty()) {
            AttributedStringBuilder emptyLine = new AttributedStringBuilder();
            emptyLine.append(" ");
            emptyLine.styled(TOOL_HINT_STYLE, "No tool calls yet.");
            result.add(fitToColumnWidth(emptyLine.toAttributedString(), toolWidth));
            while (result.size() < outputRows) {
                result.add(AttributedString.EMPTY);
            }
        } else {
            for (AttributedString line : body) {
                AttributedStringBuilder padded = new AttributedStringBuilder();
                padded.append(" ");
                padded.append(line);
                result.add(fitToColumnWidth(padded.toAttributedString(), toolWidth));
            }
        }
        return result;
    }

    private static AttributedString buildToolPaneHeader(int toolWidth, int count, int scrollOffset) {
        String title = " Tools (" + count + ")";
        String rightHint = scrollOffset > 0 ? "↑" + scrollOffset + " ^T " : "^T hide ";
        AttributedStringBuilder sb = new AttributedStringBuilder();
        sb.styled(TOOL_HEADER_STYLE, title);
        int used = title.length();
        if (used + rightHint.length() + 1 <= toolWidth) {
            sb.append(" ".repeat(toolWidth - used - rightHint.length()));
            if (scrollOffset > 0) {
                sb.styled(SCROLL_BADGE_STYLE, "↑" + scrollOffset + " ");
                sb.styled(TOOL_HINT_STYLE, "^T ");
            } else {
                sb.styled(TOOL_HINT_STYLE, rightHint);
            }
        }
        return fitToColumnWidth(sb.toAttributedString(), toolWidth);
    }

    private static AttributedString composeSplitRow(
            AttributedString left, int mainWidth, AttributedString right, int toolWidth) {
        AttributedStringBuilder sb = new AttributedStringBuilder();
        AttributedString fittedLeft = fitToColumnWidth(left, mainWidth);
        sb.append(fittedLeft);
        int pad = mainWidth - fittedLeft.columnLength();
        if (pad > 0) {
            sb.append(" ".repeat(pad));
        }
        sb.styled(SEPARATOR_STYLE, "│");
        sb.append(fitToColumnWidth(right, toolWidth));
        return sb.toAttributedString();
    }

    private static AttributedString fitToColumnWidth(AttributedString text, int maxCols) {
        if (text == null || maxCols <= 0) {
            return AttributedString.EMPTY;
        }
        if (text.columnLength() <= maxCols) {
            return text;
        }
        return text.columnSubSequence(0, maxCols);
    }

    private record RenderedInput(List<AttributedString> lines, int cursorRow, int cursorCol) {}

    private RenderedInput renderInputLocked(int safeWidth, int maxRows) {
        if (approvalPrompt != null) {
            AttributedStringBuilder sb = new AttributedStringBuilder();
            sb.styled(APPROVAL_PROMPT_STYLE, approvalPrompt);
            sb.append(approvalBuffer.toString());
            int cursorTotalCols = new AttributedString(approvalPrompt).columnLength()
                    + new AttributedString(approvalBuffer.toString()).columnLength();
            return wrapInputLine(sb.toAttributedString(), cursorTotalCols, safeWidth, maxRows);
        }

        // Input box stays live and editable even while the agent is busy!
        AttributedStringBuilder sb = new AttributedStringBuilder();
        sb.append(" ");
        sb.styled(PROMPT_TAU_STYLE, "tau");
        sb.styled(PROMPT_ARROW_STYLE, " > ");
        int promptCols = sb.columnLength();

        String rawInput = inputBuffer.toString();
        appendHighlightedInput(sb, rawInput);

        int cursorColsInInput = new AttributedString(rawInput.substring(0, inputCursor)).columnLength();
        int cursorTotalCols = promptCols + cursorColsInInput;
        return wrapInputLine(sb.toAttributedString(), cursorTotalCols, safeWidth, maxRows);
    }

    private void appendHighlightedInput(AttributedStringBuilder builder, String rawInput) {
        if (rawInput.isEmpty()) {
            return;
        }
        if (!pasteStore.hasEntries()) {
            builder.styled(USER_INPUT_STYLE, rawInput);
            return;
        }
        Matcher matcher = PasteStore.PLACEHOLDER_PATTERN.matcher(rawInput);
        int lastEnd = 0;
        while (matcher.find()) {
            String token = matcher.group();
            if (pasteStore.containsPlaceholder(token)) {
                builder.styled(USER_INPUT_STYLE, rawInput.substring(lastEnd, matcher.start()));
                builder.styled(PASTE_PLACEHOLDER_STYLE, token);
                lastEnd = matcher.end();
            }
        }
        builder.styled(USER_INPUT_STYLE, rawInput.substring(lastEnd));
    }

    private static RenderedInput wrapInputLine(
            AttributedString fullLine, int cursorTotalCols, int safeWidth, int maxRows) {
        List<AttributedString> wrapped = new ArrayList<>();
        if (fullLine.columnLength() <= safeWidth) {
            wrapped.add(fullLine);
        } else {
            wrapped.addAll(fullLine.columnSplitLength(safeWidth, true, false));
        }

        int cursorRow = cursorTotalCols / safeWidth;
        int cursorCol = cursorTotalCols % safeWidth;
        if (cursorRow >= wrapped.size()) {
            wrapped.add(AttributedString.EMPTY);
        }

        if (wrapped.size() <= maxRows) {
            return new RenderedInput(wrapped, cursorRow, cursorCol);
        }

        int windowStart = Math.max(0, Math.min(cursorRow - maxRows + 1, wrapped.size() - maxRows));
        int windowEnd = Math.min(wrapped.size(), windowStart + maxRows);
        List<AttributedString> visible = new ArrayList<>(wrapped.subList(windowStart, windowEnd));
        return new RenderedInput(visible, cursorRow - windowStart, cursorCol);
    }

    static AttributedString buildSeparatorLine(int safeWidth, int scrollOffset) {
        return buildTopSeparatorLine(safeWidth, scrollOffset, 0, "");
    }

    static AttributedString buildTopSeparatorLine(int safeWidth, int scrollOffset, int toolCalls) {
        return buildTopSeparatorLine(safeWidth, scrollOffset, toolCalls, "");
    }

    private record StyledBadge(String text, AttributedStyle style) {}

    static AttributedString buildTopSeparatorLine(
            int safeWidth, int scrollOffset, int toolCalls, String queueBadge) {
        return buildTopSeparatorLine(safeWidth, scrollOffset, toolCalls, queueBadge, "");
    }

    static AttributedString buildTopSeparatorLine(
            int safeWidth, int scrollOffset, int toolCalls, String queueBadge, String copiedBadge) {
        List<StyledBadge> badges = new ArrayList<>(4);
        if (copiedBadge != null && !copiedBadge.isEmpty()) {
            badges.add(new StyledBadge(copiedBadge, COPIED_BADGE_STYLE));
        }
        if (queueBadge != null && !queueBadge.isEmpty()) {
            badges.add(new StyledBadge(queueBadge, QUEUE_BADGE_STYLE));
        }
        if (scrollOffset > 0) {
            String scrollText = " ↑ " + scrollOffset + (scrollOffset == 1 ? " line" : " lines") + " (PgDn) ";
            badges.add(new StyledBadge(scrollText, SCROLL_BADGE_STYLE));
        }
        if (toolCalls > 0) {
            String toolText = " ▶ " + toolCalls + (toolCalls == 1 ? " tool" : " tools") + " (^T) ";
            badges.add(new StyledBadge(toolText, TOOL_BADGE_STYLE));
        }

        if (badges.isEmpty()) {
            return new AttributedString("─".repeat(safeWidth), SEPARATOR_STYLE);
        }

        int rightRule = 2;
        int minLeftRule = 2;
        List<StyledBadge> fitted = new ArrayList<>(badges.size());
        int totalBadgeCols = 0;
        for (StyledBadge badge : badges) {
            int separatorBetween = fitted.isEmpty() ? 0 : 1;
            int candidate = totalBadgeCols + separatorBetween + badge.text().length();
            if (candidate + rightRule + minLeftRule <= safeWidth) {
                fitted.add(badge);
                totalBadgeCols = candidate;
            }
        }

        if (fitted.isEmpty()) {
            return new AttributedString("─".repeat(safeWidth), SEPARATOR_STYLE);
        }

        int leftRule = safeWidth - totalBadgeCols - rightRule;
        AttributedStringBuilder sb = new AttributedStringBuilder();
        sb.styled(SEPARATOR_STYLE, "─".repeat(leftRule));
        for (int i = 0; i < fitted.size(); i++) {
            if (i > 0) {
                sb.styled(SEPARATOR_STYLE, "─");
            }
            StyledBadge badge = fitted.get(i);
            sb.styled(badge.style(), badge.text());
        }
        sb.styled(SEPARATOR_STYLE, "─".repeat(rightRule));
        return sb.toAttributedString();
    }

    private static AttributedString buildSplitSeparatorLine(
            int mainWidth,
            int mainScrollOffset,
            String queueBadge,
            String copiedBadge,
            int toolWidth,
            int toolScrollOffset) {
        AttributedStringBuilder sb = new AttributedStringBuilder();
        sb.append(buildTopSeparatorLine(mainWidth, mainScrollOffset, 0, queueBadge, copiedBadge));
        sb.styled(SEPARATOR_STYLE, "┴");
        sb.append(buildToolSeparatorSegment(toolWidth, toolScrollOffset));
        return sb.toAttributedString();
    }

    private static AttributedString buildToolSeparatorSegment(int toolWidth, int toolScrollOffset) {
        if (toolScrollOffset <= 0) {
            return new AttributedString("─".repeat(toolWidth), SEPARATOR_STYLE);
        }
        String badge = " ↑ " + toolScrollOffset + " (Alt+PgDn) ";
        if (badge.length() + 4 >= toolWidth) {
            badge = " ↑ " + toolScrollOffset + " ";
        }
        if (badge.length() + 2 >= toolWidth) {
            return new AttributedString("─".repeat(toolWidth), SEPARATOR_STYLE);
        }
        int rightRule = 1;
        int leftRule = toolWidth - badge.length() - rightRule;
        AttributedStringBuilder sb = new AttributedStringBuilder();
        sb.styled(SEPARATOR_STYLE, "─".repeat(leftRule));
        sb.styled(SCROLL_BADGE_STYLE, badge);
        sb.styled(SEPARATOR_STYLE, "─".repeat(rightRule));
        return sb.toAttributedString();
    }

    private void insertAtCursorLocked(String text) {
        inputBuffer.insert(inputCursor, text);
        inputCursor += text.length();
    }

    private void clearInputLocked() {
        inputBuffer.setLength(0);
        inputCursor = 0;
        historyIndex = -1;
        historyDraft = "";
    }

    private void handleBackspaceLocked() {
        if (inputCursor <= 0) {
            return;
        }
        int placeholderLen = pasteStore.trailingPlaceholderLength(inputBuffer.substring(0, inputCursor));
        if (placeholderLen > 0) {
            inputBuffer.delete(inputCursor - placeholderLen, inputCursor);
            inputCursor -= placeholderLen;
            return;
        }
        inputBuffer.deleteCharAt(inputCursor - 1);
        inputCursor--;
    }

    private void handleDeleteForwardLocked() {
        if (inputCursor >= inputBuffer.length()) {
            return;
        }
        int placeholderLen = pasteStore.leadingPlaceholderLength(inputBuffer.substring(inputCursor));
        if (placeholderLen > 0) {
            inputBuffer.delete(inputCursor, inputCursor + placeholderLen);
            return;
        }
        inputBuffer.deleteCharAt(inputCursor);
    }

    private void moveWordLeftLocked() {
        int pos = inputCursor;
        while (pos > 0 && Character.isWhitespace(inputBuffer.charAt(pos - 1))) {
            pos--;
        }
        while (pos > 0 && !Character.isWhitespace(inputBuffer.charAt(pos - 1))) {
            pos--;
        }
        inputCursor = pos;
    }

    private void moveWordRightLocked() {
        int len = inputBuffer.length();
        int pos = inputCursor;
        while (pos < len && !Character.isWhitespace(inputBuffer.charAt(pos))) {
            pos++;
        }
        while (pos < len && Character.isWhitespace(inputBuffer.charAt(pos))) {
            pos++;
        }
        inputCursor = pos;
    }

    private void deleteWordBackwardLocked() {
        if (inputCursor <= 0) {
            return;
        }
        int placeholderLen = pasteStore.trailingPlaceholderLength(inputBuffer.substring(0, inputCursor));
        if (placeholderLen > 0) {
            inputBuffer.delete(inputCursor - placeholderLen, inputCursor);
            inputCursor -= placeholderLen;
            return;
        }
        int end = inputCursor;
        moveWordLeftLocked();
        inputBuffer.delete(inputCursor, end);
    }

    private void historyUpLocked() {
        if (history.isEmpty()) {
            return;
        }
        if (historyIndex == -1) {
            historyDraft = inputBuffer.toString();
            historyIndex = history.size() - 1;
        } else if (historyIndex > 0) {
            historyIndex--;
        }
        setInputContentLocked(history.get(historyIndex));
    }

    private void historyDownLocked() {
        if (historyIndex == -1) {
            return;
        }
        if (historyIndex < history.size() - 1) {
            historyIndex++;
            setInputContentLocked(history.get(historyIndex));
        } else {
            historyIndex = -1;
            setInputContentLocked(historyDraft);
        }
    }

    private void setInputContentLocked(String text) {
        inputBuffer.setLength(0);
        inputBuffer.append(text);
        inputCursor = inputBuffer.length();
    }

    private void drainPendingRawInput() {
        if (terminal instanceof DumbTerminal) {
            return;
        }
        NonBlockingReader reader = terminal.reader();
        if (reader == null) {
            return;
        }
        try {
            int drained = 0;
            while (drained < 4096) {
                int ch = reader.read(10L);
                if (ch == NonBlockingReader.READ_EXPIRED || ch == NonBlockingReader.EOF) {
                    break;
                }
                drained++;
            }
        } catch (IOException ignored) {
            // Best-effort flush of stale typeahead before approval prompt
        }
    }

    private void loadHistory() {
        if (historyFile == null || !Files.exists(historyFile)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(historyFile, StandardCharsets.UTF_8);
            int start = Math.max(0, lines.size() - MAX_HISTORY_ENTRIES);
            for (int i = start; i < lines.size(); i++) {
                String parsed = parseHistoryLine(lines.get(i));
                if (!parsed.isBlank()) {
                    history.add(parsed);
                }
            }
        } catch (IOException ignored) {
            // Degrade gracefully when history file cannot be read
        }
    }

    private void recordHistory(String entry) {
        if (entry == null || entry.isBlank()) {
            return;
        }
        if (!history.isEmpty() && history.get(history.size() - 1).equals(entry)) {
            return;
        }
        history.add(entry);
        if (history.size() > MAX_HISTORY_ENTRIES) {
            history.remove(0);
        }
        if (historyFile != null) {
            try {
                Path parent = historyFile.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                String escaped = entry.replace("\\", "\\\\").replace("\n", "\\n");
                String serialized = System.currentTimeMillis() + ":" + escaped + "\n";
                Files.writeString(
                        historyFile,
                        serialized,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            } catch (IOException ignored) {
                // Degrade gracefully when history file is not writable
            }
        }
    }

    static String parseHistoryLine(String rawLine) {
        if (rawLine == null || rawLine.isEmpty()) {
            return "";
        }
        String body = rawLine;
        int colon = rawLine.indexOf(':');
        if (colon > 0 && isDigits(rawLine, colon)) {
            body = rawLine.substring(colon + 1);
        }
        return body.replace("\\n", "\n").replace("\\\\", "\\");
    }

    private static boolean isDigits(String s, int endExclusive) {
        for (int i = 0; i < endExclusive; i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static Size resolveTerminalSize(Terminal terminal) {
        Size size = terminal != null ? terminal.getSize() : null;
        int cols = size != null && size.getColumns() >= 20 ? size.getColumns() : 80;
        int rows = size != null && size.getRows() >= 8 ? size.getRows() : 24;
        return new Size(cols, rows);
    }

    private static KeyMap<InputAction> buildKeyMap(Terminal terminal) {
        KeyMap<InputAction> map = new KeyMap<>();
        map.setAmbiguousTimeout(AMBIGUOUS_KEY_TIMEOUT_MS);
        map.bind(InputAction.SELF_INSERT, KeyMap.range(" -~"));
        map.setUnicode(InputAction.SELF_INSERT);
        map.setNomatch(InputAction.NOOP);

        map.bind(InputAction.ENTER, "\r", "\n");
        map.bind(
                InputAction.SEND_NOW,
                "\t",
                "\u001b\r",
                "\u001b\n",
                "\u001b[13;2u",
                "\u001b[27;2;13~",
                "\u001b[13;5u",
                "\u001b[27;5;13~");
        map.bind(InputAction.ESCAPE, "\u001b");

        map.bind(InputAction.BACKSPACE, "\u007f", "\u0008");
        map.bind(InputAction.DELETE, "\u001b[3~");
        bindCapability(map, terminal, Capability.key_dc, InputAction.DELETE);

        map.bind(InputAction.LEFT, "\u001b[D", "\u001bOD");
        bindCapability(map, terminal, Capability.key_left, InputAction.LEFT);
        map.bind(InputAction.RIGHT, "\u001b[C", "\u001bOC");
        bindCapability(map, terminal, Capability.key_right, InputAction.RIGHT);

        map.bind(InputAction.WORD_LEFT, "\u001bb", "\u001b[1;5D", "\u001b[1;3D");
        map.bind(InputAction.WORD_RIGHT, "\u001bf", "\u001b[1;5C", "\u001b[1;3C");

        map.bind(InputAction.HOME, KeyMap.ctrl('A'), "\u001b[H", "\u001bOH", "\u001b[1~");
        bindCapability(map, terminal, Capability.key_home, InputAction.HOME);
        map.bind(InputAction.END, KeyMap.ctrl('E'), "\u001b[F", "\u001bOF", "\u001b[4~");
        bindCapability(map, terminal, Capability.key_end, InputAction.END);

        map.bind(InputAction.KILL_TO_END, KeyMap.ctrl('K'));
        map.bind(InputAction.KILL_LINE, KeyMap.ctrl('U'));
        map.bind(InputAction.DELETE_WORD_BACKWARD, KeyMap.ctrl('W'), "\u001b\u007f");

        map.bind(InputAction.HISTORY_UP, "\u001b[A", "\u001bOA");
        bindCapability(map, terminal, Capability.key_up, InputAction.HISTORY_UP);
        map.bind(InputAction.HISTORY_DOWN, "\u001b[B", "\u001bOB");
        bindCapability(map, terminal, Capability.key_down, InputAction.HISTORY_DOWN);

        map.bind(InputAction.PAGE_UP, "\u001b[5~", "\u001b[5;2~");
        bindCapability(map, terminal, Capability.key_ppage, InputAction.PAGE_UP);
        map.bind(InputAction.PAGE_DOWN, "\u001b[6~", "\u001b[6;2~");
        bindCapability(map, terminal, Capability.key_npage, InputAction.PAGE_DOWN);

        map.bind(InputAction.SCROLL_LINE_UP, "\u001b[1;2A", "\u001b[1;5A");
        map.bind(InputAction.SCROLL_LINE_DOWN, "\u001b[1;2B", "\u001b[1;5B");
        map.bind(InputAction.SCROLL_STEP_UP, "\u001b[1;3A");
        map.bind(InputAction.SCROLL_STEP_DOWN, "\u001b[1;3B");
        map.bind(InputAction.SCROLL_TOP, "\u001b[1;2H", "\u001b[1;5H");
        map.bind(InputAction.SCROLL_BOTTOM, "\u001b[1;2F", "\u001b[1;5F");

        map.bind(InputAction.SCROLL_PAGE_UP_TOOLS, "\u001b[5;3~", "\u001b[5;5~");
        map.bind(InputAction.SCROLL_PAGE_DOWN_TOOLS, "\u001b[6;3~", "\u001b[6;5~");

        map.bind(InputAction.TOGGLE_TOOL_PANE, KeyMap.ctrl('T'));
        map.bind(InputAction.MOUSE_SGR, "\u001b[<");
        map.bind(InputAction.MOUSE_X10, "\u001b[M");

        map.bind(InputAction.BRACKETED_PASTE, LineReaderImpl.BRACKETED_PASTE_BEGIN);
        map.bind(InputAction.INTERRUPT, KeyMap.ctrl('C'));
        map.bind(InputAction.EOF_OR_DELETE, KeyMap.ctrl('D'));
        map.bind(InputAction.REDRAW, KeyMap.ctrl('L'));
        return map;
    }

    private static void bindCapability(
            KeyMap<InputAction> map, Terminal terminal, Capability capability, InputAction action) {
        String seq = KeyMap.key(terminal, capability);
        if (seq != null && !seq.isEmpty()) {
            map.bind(action, seq);
        }
    }

    private final class OutputLogWriter extends Writer {

        @Override
        public void write(char[] cbuf, int off, int len) {
            if (len <= 0) {
                return;
            }
            String chunk = new String(cbuf, off, len);
            synchronized (renderLock) {
                outputLog.append(chunk);
            }
        }

        @Override
        public void flush() {
            synchronized (renderLock) {
                renderLocked();
            }
        }

        @Override
        public void close() {
            flush();
        }
    }

    static final class OutputLog {

        private final List<String> completedLines = new ArrayList<>();
        private final StringBuilder currentLine = new StringBuilder();
        private final List<AttributedString> cachedWrappedCompleted = new ArrayList<>();
        private int cachedWidth = -1;
        private int cachedCompletedCount = 0;
        private int lastTotalWrappedCount = 0;
        private int scrollOffset = 0;

        boolean isEmpty() {
            return completedLines.isEmpty() && currentLine.isEmpty();
        }

        void replaceCurrentLine(String ansiLine) {
            currentLine.setLength(0);
            if (ansiLine != null && !ansiLine.isEmpty()) {
                currentLine.append(ansiLine);
            }
        }

        void append(String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch == '\r') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                        continue;
                    }
                    currentLine.setLength(0);
                } else if (ch == '\n') {
                    completedLines.add(currentLine.toString());
                    currentLine.setLength(0);
                    if (completedLines.size() > MAX_OUTPUT_LINES) {
                        completedLines.remove(0);
                        invalidateWrapCache();
                    }
                } else if (ch == '\t') {
                    currentLine.append("    ");
                } else {
                    currentLine.append(ch);
                }
            }
        }

        void clear() {
            completedLines.clear();
            currentLine.setLength(0);
            invalidateWrapCache();
            scrollOffset = 0;
        }

        void ensureSingleBlankLine() {
            if (isEmpty()) {
                return;
            }
            if (!currentLine.isEmpty()) {
                append("\n");
            }
            int removed = 0;
            while (completedLines.size() > 1
                    && completedLines.get(completedLines.size() - 1).isEmpty()
                    && completedLines.get(completedLines.size() - 2).isEmpty()) {
                completedLines.remove(completedLines.size() - 1);
                removed++;
            }
            if (removed > 0) {
                invalidateWrapCache();
            }
            if (!completedLines.isEmpty() && !completedLines.get(completedLines.size() - 1).isEmpty()) {
                append("\n");
            }
        }

        int scrollOffset() {
            return scrollOffset;
        }

        void scrollToBottom() {
            scrollOffset = 0;
        }

        void scrollToTop(int width, int viewportHeight) {
            int total = wrappedLines(width).size();
            scrollOffset = Math.max(0, total - viewportHeight);
        }

        void scrollUp(int delta, int width, int viewportHeight) {
            int total = wrappedLines(width).size();
            int maxScroll = Math.max(0, total - viewportHeight);
            scrollOffset = Math.min(maxScroll, scrollOffset + Math.max(0, delta));
        }

        void scrollDown(int delta) {
            scrollOffset = Math.max(0, scrollOffset - Math.max(0, delta));
        }

        void clampScroll(int maxScroll) {
            if (scrollOffset > maxScroll) {
                scrollOffset = Math.max(0, maxScroll);
            }
        }

        List<AttributedString> wrappedLines(int width) {
            int safeWidth = Math.max(1, width);
            boolean sameWidth = (cachedWidth == safeWidth);
            if (!sameWidth) {
                cachedWrappedCompleted.clear();
                cachedCompletedCount = 0;
                cachedWidth = safeWidth;
            }
            while (cachedCompletedCount < completedLines.size()) {
                appendWrapped(cachedWrappedCompleted, completedLines.get(cachedCompletedCount), safeWidth);
                cachedCompletedCount++;
            }
            List<AttributedString> result;
            if (currentLine.isEmpty()) {
                result = cachedWrappedCompleted;
            } else {
                List<AttributedString> combined = new ArrayList<>(cachedWrappedCompleted.size() + 2);
                combined.addAll(cachedWrappedCompleted);
                appendWrapped(combined, currentLine.toString(), safeWidth);
                result = combined;
            }
            if (sameWidth && scrollOffset > 0) {
                int added = result.size() - lastTotalWrappedCount;
                if (added > 0) {
                    scrollOffset += added;
                }
            }
            lastTotalWrappedCount = result.size();
            return result;
        }

        private void invalidateWrapCache() {
            cachedWrappedCompleted.clear();
            cachedCompletedCount = 0;
            lastTotalWrappedCount = 0;
            cachedWidth = -1;
        }

        private static void appendWrapped(List<AttributedString> target, String ansiLine, int safeWidth) {
            if (ansiLine == null || ansiLine.isEmpty()) {
                target.add(AttributedString.EMPTY);
                return;
            }
            AttributedString attributed = AttributedString.fromAnsi(ansiLine);
            if (attributed.columnLength() <= safeWidth) {
                target.add(attributed);
            } else {
                target.addAll(attributed.columnSplitLength(safeWidth, true, false));
            }
        }
    }
}
