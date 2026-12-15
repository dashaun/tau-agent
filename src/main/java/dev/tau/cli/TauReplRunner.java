package dev.tau.cli;

import dev.tau.agent.AgentLoopService;
import dev.tau.agent.AgentSession;
import dev.tau.agent.AgentSession.ApprovalMode;
import dev.tau.agent.ToolApprovalHandler;
import dev.tau.agent.ToolApprovalHandler.ApprovalDecision;
import dev.tau.agent.ToolExecutionListener;
import dev.tau.config.GatewayModelDiscovery.DiscoveredModel;
import dev.tau.config.GatewayModelDiscovery.DiscoveryResult;
import dev.tau.config.ModelClientRegistry;
import dev.tau.config.ModelClientRegistry.ModelDescriptor;
import dev.tau.config.ModelConfig;
import dev.tau.config.SessionProperties.CompactionProperties;
import dev.tau.config.TauProperties;
import dev.tau.session.FileSessionRepository;
import dev.tau.session.FileSessionRepository.SessionResolution;
import dev.tau.session.FileSessionRepository.SessionSummary;
import dev.tau.tools.CodingTools;
import dev.tau.tools.WorkspaceSandbox;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.NonBlockingReader;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolution;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolver;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Interactive JLine 3 REPL and one-shot CLI entry point for Tau.
 */
@Component
@ConditionalOnProperty(name = "tau.cli.enabled", havingValue = "true", matchIfMissing = true)
public class TauReplRunner implements CommandLineRunner {

    static final String[] LOGO_LINES = {
        "▄█████████╗",
        "▀╚══██╔═══╝",
        "   ██╔╝ ▄  ",
        "   ╚█████╗ ",
        "    ╚════╝ "
    };

    private static final DateTimeFormatter SESSION_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final AgentLoopService agentLoopService;
    private final AgentsMdResolver agentsMdResolver;
    private final WorkspaceSandbox sandbox;
    private final TauProperties properties;
    private final ModelClientRegistry modelClientRegistry;
    private final SessionService sessionService;
    private final SessionRepository sessionRepository;
    private final PathMentions pathMentions;

    public TauReplRunner(
            AgentLoopService agentLoopService,
            AgentsMdResolver agentsMdResolver,
            WorkspaceSandbox sandbox,
            TauProperties properties,
            ModelClientRegistry modelClientRegistry,
            SessionService sessionService,
            SessionRepository sessionRepository) {
        this.agentLoopService = agentLoopService;
        this.agentsMdResolver = agentsMdResolver;
        this.sandbox = sandbox;
        this.properties = properties;
        this.modelClientRegistry = modelClientRegistry;
        this.sessionService = sessionService;
        this.sessionRepository = sessionRepository;
        this.pathMentions = new PathMentions(sandbox);
    }

    record ParsedCliArgs(
            String sessionId,
            String promptFile,
            String oneShotPrompt,
            boolean hasExplicitModelOption,
            String parseError) {}

    @Override
    public void run(String... args) throws Exception {
        ParsedCliArgs parsed = parseCliArgs(args);
        PrintWriter startupOut =
                new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true);
        if (parsed.parseError() != null) {
            startupOut.println(AnsiStyle.red(parsed.parseError()));
            startupOut.flush();
            return;
        }

        Optional<String> resolvedPrompt = resolveOneShotPrompt(parsed, sandbox.root(), startupOut);
        if (resolvedPrompt.isEmpty()) {
            return;
        }

        Optional<AgentSession> maybeSession = resolveStartupSession(parsed, startupOut);
        if (maybeSession.isEmpty()) {
            return;
        }
        AgentSession session = maybeSession.get();

        if (!resolvedPrompt.get().isEmpty()) {
            runOneShot(session, resolvedPrompt.get());
        } else {
            runInteractiveRepl(session);
        }
    }

    private void runOneShot(AgentSession session, String prompt) {
        PrintWriter out = new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true);
        Optional<String> missingKey = modelClientRegistry.missingApiKeyMessage(session.activeModel());
        if (missingKey.isPresent()) {
            out.println(AnsiStyle.red(missingKey.get()));
            return;
        }

        BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        ToolApprovalHandler approvalHandler = (toolName, formattedArgs) ->
                promptApprovalWithReader(toolName, out, stdin);

        try {
            agentLoopService.runTurn(session, pathMentions.expand(prompt), approvalHandler, out);
        } catch (Exception ex) {
            out.println(AnsiStyle.red("Error: " + formatErrorMessage(ex)));
        }
    }

    private void runInteractiveRepl(AgentSession initialSession) throws IOException {
        try (Terminal terminal = createTerminal()) {
            Path historyFile = resolveHistoryFile();
            if (TauFullScreenUi.supportsFullScreen(terminal)) {
                runFullScreenRepl(terminal, historyFile, initialSession);
            } else {
                runClassicRepl(terminal, historyFile, initialSession);
            }
        }
    }

    private void runFullScreenRepl(Terminal terminal, Path historyFile, AgentSession initialSession) {
        AtomicReference<AgentSession> sessionRef = new AtomicReference<>(initialSession);
        try (TauFullScreenUi ui =
                new TauFullScreenUi(
                        terminal,
                        historyFile,
                        buildFooterState(initialSession),
                        modelClientRegistry::availableModelNames,
                        sandbox)) {
            ui.open();
            PrintWriter out = ui.outputWriter();

            printFullScreenHeader(sessionRef.get(), out);
            replaySessionHistory(sessionRef.get(), out, ui);

            ToolExecutionListener toolListener = ui.createToolExecutionListener();
            ToolApprovalHandler approvalHandler = (toolName, formattedArgs) ->
                    ui.requestApprovalFromWorker(toolName);

            while (true) {
                Optional<TauFullScreenUi.SubmittedPrompt> submitted = ui.pollQueuedPrompt();
                if (submitted.isEmpty()) {
                    submitted = ui.readPrompt(() -> buildFooterState(sessionRef.get()));
                }
                if (submitted.isEmpty()) {
                    break;
                }

                String displayLine = submitted.get().displayLine().trim();
                String trimmed = submitted.get().expandedLine().trim();
                if (trimmed.isEmpty()) {
                    continue;
                }

                AgentSession session = sessionRef.get();
                ui.ensureSingleBlankLine();
                out.println(formatUserInputLine(displayLine));
                out.flush();

                if (trimmed.startsWith("/") && !trimmed.contains("\n") && !"/continue".equalsIgnoreCase(trimmed)) {
                    String[] parts = trimmed.split("\\s+", 2);
                    String cmd = parts[0].toLowerCase(Locale.ROOT);
                    String arg = parts.length > 1 ? parts[1].trim() : "";

                    if ("/clear".equals(cmd)) {
                        AgentSession fresh = agentLoopService.resetSession(session);
                        sessionRef.set(fresh);
                        ui.clearOutput();
                        printFullScreenHeader(fresh, out);
                        out.println(AnsiStyle.green(
                                "Session cleared. Started fresh session " + shortSessionId(fresh.sessionId()) + "."));
                        out.flush();
                        ui.updateFooter(buildFooterState(fresh));
                        continue;
                    }
                    if ("/tools".equals(cmd)) {
                        handleToolsPaneCommand(arg, ui, out);
                        out.flush();
                        continue;
                    }
                    SlashCommandResult result = handleSlashCommand(trimmed, session, out);
                    boolean switchedSession = !result.session().sessionId().equals(session.sessionId());
                    sessionRef.set(result.session());
                    if (switchedSession && "/resume".equals(cmd)) {
                        ui.clearOutput();
                        printFullScreenHeader(result.session(), out);
                        replaySessionHistory(result.session(), out, ui);
                        out.println();
                        out.println(AnsiStyle.green("Resumed session " + shortSessionId(result.session().sessionId()) + "."));
                    }
                    out.flush();
                    ui.updateFooter(buildFooterState(result.session()));
                    if (result.shouldExit()) {
                        break;
                    }
                    continue;
                }

                Optional<String> missingKey = modelClientRegistry.missingApiKeyMessage(session.activeModel());
                if (missingKey.isPresent()) {
                    out.println(AnsiStyle.red(missingKey.get()));
                    out.flush();
                    continue;
                }

                String promptToSend = pathMentions.expand(trimmed);
                ui.setBusy(true, "thinking...", buildFooterState(session));
                AtomicReference<AgentLoopService.TurnStatus> turnStatusRef =
                        new AtomicReference<>(AgentLoopService.TurnStatus.COMPLETED);
                TauFullScreenUi.BusyTurnResult busyResult = ui.runBusyTurn(
                        cancelSignal -> {
                            try {
                                AgentLoopService.TurnStatus status = agentLoopService.runTurn(
                                        session, promptToSend, approvalHandler, out, toolListener, cancelSignal);
                                turnStatusRef.set(status);
                            } catch (Exception ex) {
                                if (!cancelSignal.getAsBoolean()) {
                                    ui.finishToolSymbolRun();
                                    out.println(AnsiStyle.red("Error: " + formatErrorMessage(ex)));
                                }
                            }
                            out.flush();
                        },
                        () -> buildFooterState(session));
                ui.finishToolSymbolRun();
                if (busyResult == TauFullScreenUi.BusyTurnResult.SEND_QUEUED_NOW) {
                    out.println(AnsiStyle.cyan("↻ Sending queued message immediately..."));
                    out.flush();
                } else if (busyResult == TauFullScreenUi.BusyTurnResult.CANCELLED
                        || turnStatusRef.get() == AgentLoopService.TurnStatus.CANCELLED) {
                    List<TauFullScreenUi.SubmittedPrompt> cleared = ui.clearQueuedPrompts();
                    if (!cleared.isEmpty()) {
                        ui.restoreInputIfEmpty(cleared.getFirst().displayLine());
                        out.println(AnsiStyle.yellow(
                                "(cancelled · cleared " + cleared.size() + " queued "
                                        + (cleared.size() == 1 ? "message" : "messages") + ")"));
                    } else {
                        out.println(AnsiStyle.yellow("(cancelled)"));
                    }
                    out.flush();
                }
                ui.setBusy(false, "", buildFooterState(session));
            }
        }
    }

    static String formatUserInputLine(String text) {
        String prefix = AnsiStyle.boldSpringGreen("tau") + AnsiStyle.gray(" > ");
        if (text == null || text.isEmpty()) {
            return prefix;
        }
        if (!text.contains("\n")) {
            return prefix + AnsiStyle.springGreen(text);
        }
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        sb.append(prefix).append(AnsiStyle.springGreen(lines[0]));
        for (int i = 1; i < lines.length; i++) {
            sb.append('\n').append(AnsiStyle.springGreen(lines[i]));
        }
        return sb.toString();
    }

    static void handleToolsPaneCommand(String arg, TauFullScreenUi ui, PrintWriter out) {
        String normalized = arg == null ? "" : arg.trim().toLowerCase(Locale.ROOT);
        switch (normalized) {
            case "" -> {
                ui.toggleToolPane();
                out.println(AnsiStyle.gray(
                        "Tools pane " + (ui.isToolPaneOpen() ? "opened" : "hidden") + " (shortcut: Ctrl+T)."));
            }
            case "open", "show", "on" -> {
                ui.setToolPaneOpen(true);
                out.println(AnsiStyle.gray("Tools pane opened (shortcut: Ctrl+T)."));
            }
            case "close", "hide", "off" -> {
                ui.setToolPaneOpen(false);
                out.println(AnsiStyle.gray("Tools pane hidden (shortcut: Ctrl+T)."));
            }
            case "clear" -> {
                ui.clearToolLog();
                out.println(AnsiStyle.gray("Cleared tool execution history."));
            }
            default -> out.println(AnsiStyle.yellow("Usage: /tools [open|close|clear] (or press Ctrl+T to toggle)."));
        }
    }

    void replaySessionHistory(AgentSession session, PrintWriter out, TauFullScreenUi ui) {
        if (session == null || sessionService.findById(session.sessionId()) == null) {
            return;
        }
        List<Message> activeMessages = sessionService.getActiveMessages(session.sessionId());
        if (activeMessages.isEmpty()) {
            return;
        }
        out.println();
        out.println(AnsiStyle.dim("─── Previous conversation ───"));
        for (Message message : activeMessages) {
            if (message instanceof UserMessage user) {
                String text = user.getText();
                if (text != null && !text.isBlank()) {
                    ui.ensureSingleBlankLine();
                    out.println(formatUserInputLine(text.trim()));
                }
            } else if (message instanceof AssistantMessage assistant) {
                String text = assistant.getText();
                if (text != null && !text.isBlank()) {
                    boolean afterToolSymbols = ui.isInToolSymbolRun();
                    ui.finishToolSymbolRun();
                    if (afterToolSymbols) {
                        ui.ensureSingleBlankLine();
                    }
                    out.println(text.trim());
                }
                if (assistant.hasToolCalls()) {
                    for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                        boolean readOnly = CodingTools.isReadOnly(call.name());
                        String summary = readOnly
                                ? agentLoopService.buildReadOnlySummary(call.name(), call.arguments())
                                : call.name();
                        ui.recordReplayedToolCall(call.name(), summary, call.arguments(), readOnly);
                    }
                }
            }
        }
        ui.finishToolSymbolRun();
        out.flush();
    }

    private void runClassicRepl(Terminal terminal, Path historyFile, AgentSession initialSession) {
        PrintWriter out = terminal.writer();

        TauLineReader replReader = new TauLineReader(terminal, historyFile);
        replReader.setCompleter(
                new SlashCommandCompleter(modelClientRegistry::availableModelNames, sandbox));

        LineReader approvalReader = LineReaderBuilder.builder()
                .terminal(terminal)
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .build();
        approvalReader.setVariable(LineReader.HISTORY_SIZE, 0);

        AgentSession session = initialSession;
        printBanner(session, out);

        Optional<String> startupMissingKey =
                modelClientRegistry.missingApiKeyMessage(session.activeModel());
        if (startupMissingKey.isPresent()) {
            out.println(AnsiStyle.yellow("Warning: " + startupMissingKey.get()));
            out.println();
            out.flush();
        }

        ToolApprovalHandler approvalHandler = (toolName, formattedArgs) ->
                promptApprovalWithLineReader(toolName, terminal, approvalReader, out);

        String prompt = AnsiStyle.boldSpringGreen("tau") + AnsiStyle.gray(" > ");

        while (true) {
            String line;
            try {
                line = replReader.readLine(prompt);
            } catch (UserInterruptException ex) {
                out.println(AnsiStyle.gray("(interrupted - type /exit or press Ctrl+D to quit)"));
                out.flush();
                continue;
            } catch (EndOfFileException ex) {
                out.println(AnsiStyle.gray("Goodbye."));
                out.flush();
                break;
            }

            if (line == null) {
                break;
            }

            String expanded = replReader.expandPastedText(line);
            String trimmed = expanded.trim();
            if (trimmed.isEmpty()) {
                continue;
            }

            if (trimmed.startsWith("/") && !trimmed.contains("\n") && !"/continue".equalsIgnoreCase(trimmed)) {
                SlashCommandResult result = handleSlashCommand(trimmed, session, out);
                session = result.session();
                if (result.shouldExit()) {
                    break;
                }
                continue;
            }

            Optional<String> missingKey = modelClientRegistry.missingApiKeyMessage(session.activeModel());
            if (missingKey.isPresent()) {
                out.println(AnsiStyle.red(missingKey.get()));
                out.flush();
                continue;
            }

            out.println();
            try {
                agentLoopService.runTurn(session, pathMentions.expand(trimmed), approvalHandler, out);
            } catch (Exception ex) {
                out.println(AnsiStyle.red("Error: " + formatErrorMessage(ex)));
            }
            out.println();
            out.flush();
        }
    }

    FooterState buildFooterState(AgentSession session) {
        ModelDescriptor descriptor = modelClientRegistry.describe(session.activeModel());
        long usedTokens = agentLoopService.estimateContextTokens(session);
        return new FooterState(
                descriptor.name(),
                usedTokens,
                descriptor.contextWindow(),
                sandbox.root(),
                session.sessionId(),
                session.approvalMode());
    }

    void printFullScreenHeader(AgentSession session, PrintWriter out) {
        String version = TauCliOptions.version();
        String versionLabel = "unknown".equals(version) ? "" : "v" + version;

        out.println(AnsiStyle.styleAnsiLogoLine(LOGO_LINES[0]));
        out.println(AnsiStyle.styleAnsiLogoLine(LOGO_LINES[1]));
        if (!versionLabel.isEmpty()) {
            out.println(AnsiStyle.styleAnsiLogoLine(LOGO_LINES[2]) + "   " + AnsiStyle.springGreen(versionLabel));
        } else {
            out.println(AnsiStyle.styleAnsiLogoLine(LOGO_LINES[2]));
        }
        out.println(AnsiStyle.styleAnsiLogoLine(LOGO_LINES[3])
                + "   "
                + AnsiStyle.gray("Java 25 + Spring AI 2.1 Coding Agent"));
        out.println(AnsiStyle.styleAnsiLogoLine(LOGO_LINES[4]));
        out.println();

        if (agentsMdResolver != null) {
            AgentsMdResolution resolution = resolveAgentsMd();
            out.println(AnsiStyle.dim("AGENTS:   ") + formatAgentsSummary(resolution));
        }
        if (!sandbox.allowedRoots().isEmpty()) {
            String roots = sandbox.allowedRoots().stream()
                    .map(Path::toString)
                    .collect(Collectors.joining(", "));
            out.println(AnsiStyle.dim("Allowed:  ") + roots);
        }
        out.println(AnsiStyle.dim("Commands: ")
                + AnsiStyle.gray("/help  /tools  /sessions  /resume  /compact  /clear  /agents  /model  /approval  /exit"));
        out.println(AnsiStyle.dim("Keys:     ")
                + AnsiStyle.gray("Scroll/PgUp/PgDn · Drag to copy · Ctrl+T tools · Esc cancel · Tab/Alt+Enter send queued now"));

        Optional<String> missingKey = modelClientRegistry.missingApiKeyMessage(session.activeModel());
        if (missingKey.isPresent()) {
            out.println();
            out.println(AnsiStyle.yellow("Warning: " + missingKey.get()));
        }
        out.flush();
    }

    private record SlashCommandResult(AgentSession session, boolean shouldExit) {}

    private SlashCommandResult handleSlashCommand(String input, AgentSession session, PrintWriter out) {
        String[] parts = input.split("\\s+", 2);
        String command = parts[0].toLowerCase(Locale.ROOT);
        String arg = parts.length > 1 ? parts[1].trim() : "";

        return switch (command) {
            case "/help" -> {
                printHelp(out);
                yield new SlashCommandResult(session, false);
            }
            case "/tools" -> {
                out.println(AnsiStyle.gray("The right-side tools pane is only available in full-screen terminal mode."));
                out.flush();
                yield new SlashCommandResult(session, false);
            }
            case "/sessions" -> {
                printSessions(session, out);
                yield new SlashCommandResult(session, false);
            }
            case "/resume" -> {
                AgentSession resumed = handleResumeCommand(arg, session, out);
                out.flush();
                yield new SlashCommandResult(resumed, false);
            }
            case "/compact" -> {
                handleCompactCommand(arg, session, out);
                out.flush();
                yield new SlashCommandResult(session, false);
            }
            case "/clear" -> {
                AgentSession fresh = agentLoopService.resetSession(session);
                out.println(AnsiStyle.green("Session cleared. Started fresh session " + shortSessionId(fresh.sessionId()) + "."));
                out.flush();
                yield new SlashCommandResult(fresh, false);
            }
            case "/agents" -> {
                printAgentsStatus(out);
                yield new SlashCommandResult(session, false);
            }
            case "/model" -> {
                handleModelCommand(arg, session, out);
                out.flush();
                yield new SlashCommandResult(session, false);
            }
            case "/approval" -> {
                handleApprovalCommand(arg, session, out);
                out.flush();
                yield new SlashCommandResult(session, false);
            }
            case "/exit", "/quit" -> {
                out.println(AnsiStyle.gray("Goodbye."));
                out.flush();
                yield new SlashCommandResult(session, true);
            }
            default -> {
                out.println(AnsiStyle.yellow("Unknown command: " + command + ". Type /help for available commands."));
                out.flush();
                yield new SlashCommandResult(session, false);
            }
        };
    }

    private void printBanner(AgentSession session, PrintWriter out) {
        AgentsMdResolution resolution = resolveAgentsMd();
        String agentsSummary = formatAgentsSummary(resolution);
        ModelDescriptor modelDescriptor = modelClientRegistry.describe(session.activeModel());

        for (String logoLine : LOGO_LINES) {
            out.println(AnsiStyle.styleAnsiLogoLine(logoLine));
        }
        out.println(AnsiStyle.gray("  Java 25 + Spring AI 2.1 Coding Agent"));
        out.println();
        out.println("  " + AnsiStyle.dim("Model:    ") + formatModelDescriptor(modelDescriptor));
        out.println("  " + AnsiStyle.dim("Session:  ") + formatSessionStatus(session));
        out.println("  " + AnsiStyle.dim("Approval: ") + formatApprovalBadge(session.approvalMode()));
        out.println("  " + AnsiStyle.dim("CWD:      ") + sandbox.root());
        if (!sandbox.allowedRoots().isEmpty()) {
            String roots = sandbox.allowedRoots().stream()
                    .map(Path::toString)
                    .collect(Collectors.joining(", "));
            out.println("  " + AnsiStyle.dim("Allowed:  ") + roots);
        }
        out.println("  " + AnsiStyle.dim("AGENTS:   ") + agentsSummary);
        out.println("  " + AnsiStyle.dim("Commands: ")
                + AnsiStyle.gray("/help  /sessions  /resume  /compact  /clear  /agents  /model  /approval  /exit"));
        out.println();
        out.flush();
    }

    private void printHelp(PrintWriter out) {
        out.println(AnsiStyle.bold("Available commands:"));
        out.println("  " + AnsiStyle.cyan("/help") + "               Show this help message");
        out.println("  " + AnsiStyle.cyan("/tools [action]") + "     Toggle or control the right-side tool pane (open | close | clear; Ctrl+T)");
        out.println("  " + AnsiStyle.cyan("/sessions") + "           List saved sessions");
        out.println("  " + AnsiStyle.cyan("/resume <id>") + "        Resume a saved session by ID or unique prefix");
        out.println("  " + AnsiStyle.cyan("/continue") + "           Continue an interrupted turn");
        out.println("  " + AnsiStyle.cyan("/compact [n]") + "        Compact session history with recursive summarization (keep last n turns)");
        out.println("  " + AnsiStyle.cyan("/clear") + "              Delete the current session and start a fresh one");
        out.println("  " + AnsiStyle.cyan("/agents") + "             Display detected AGENTS.md file(s) and status");
        out.println("  " + AnsiStyle.cyan("/model [name|refresh]") + " Show models, refresh gateways, or switch the active model");
        out.println("  " + AnsiStyle.cyan("/approval [mode]") + "    Show or set tool approval mode (auto-approve | ask-always)");
        out.println("  " + AnsiStyle.cyan("/exit") + "               Exit tau");
        out.println();
        out.println(AnsiStyle.bold("Tips:"));
        out.println("  " + AnsiStyle.cyan("@path") + "                Attach a file or list a directory inline (Tab completes paths)");
        out.println();
        out.println(AnsiStyle.bold("Tool safety policy:"));
        out.println("  " + AnsiStyle.yellow("Default mode:    ") + "auto-approve (all tools run without prompting)");
        out.println("  " + AnsiStyle.green("Ask mode:        ") + "/approval ask-always prompts before writeFile, editFile, bash");
        out.flush();
    }

    static void handleApprovalCommand(String arg, AgentSession session, PrintWriter out) {
        if (arg == null || arg.isBlank()) {
            printApprovalStatus(session, out);
            return;
        }
        Optional<ApprovalMode> parsed = ApprovalMode.parse(arg);
        if (parsed.isEmpty()) {
            out.println(AnsiStyle.yellow(
                    "Unknown approval mode: " + arg.trim()
                            + ". Use /approval auto-approve or /approval ask-always."));
            return;
        }
        ApprovalMode mode = parsed.get();
        session.setApprovalMode(mode);
        if (mode == ApprovalMode.AUTO_APPROVE) {
            out.println("Approval mode set to: "
                    + AnsiStyle.boldYellow(mode.cliName())
                    + AnsiStyle.gray(" (all tool calls will run without prompting)"));
        } else {
            out.println("Approval mode set to: "
                    + AnsiStyle.boldGreen(mode.cliName())
                    + AnsiStyle.gray(" (mutating and shell tools will prompt before running)"));
        }
    }

    private static void printApprovalStatus(AgentSession session, PrintWriter out) {
        ApprovalMode mode = session.approvalMode();
        String styledMode = mode == ApprovalMode.AUTO_APPROVE
                ? AnsiStyle.boldYellow(mode.cliName())
                : AnsiStyle.boldGreen(mode.cliName());
        out.println("Approval mode: " + styledMode);
        if (mode == ApprovalMode.ASK_ALWAYS) {
            List<String> alwaysAllowed = session.alwaysAllowedTools();
            if (!alwaysAllowed.isEmpty()) {
                out.println(AnsiStyle.gray(
                        "Session-allowed tools: " + String.join(", ", alwaysAllowed)
                                + " (run /approval ask-always to reset)"));
            }
        }
        out.println(AnsiStyle.gray("Switch with: /approval auto-approve  or  /approval ask-always"));
    }

    public void handleModelCommand(String arg, AgentSession session, PrintWriter out) {
        if (arg == null || arg.isBlank()) {
            printModelStatus(session, out);
            return;
        }
        String trimmed = arg.trim();
        if ("refresh".equalsIgnoreCase(trimmed)) {
            if (modelClientRegistry.configuredGateways().isEmpty()) {
                out.println(AnsiStyle.yellow("No model gateways are configured under tau.gateways."));
                return;
            }
            List<DiscoveryResult> results = modelClientRegistry.refreshGateways();
            for (DiscoveryResult result : results) {
                if (result.hasError()) {
                    out.println(AnsiStyle.yellow("Gateway '" + result.gatewayName() + "': " + result.errorMessage()));
                } else {
                    String excludedNote = result.excludedReasons().isEmpty()
                            ? ""
                            : " (" + result.excludedReasons().size() + " excluded)";
                    out.println(AnsiStyle.green(
                            "Refreshed gateway '"
                                    + result.gatewayName()
                                    + "': "
                                    + result.included().size()
                                    + " models"
                                    + excludedNote
                                    + "."));
                }
            }
            out.println();
            printModelStatus(session, out);
            return;
        }

        Optional<String> excluded = modelClientRegistry.excludedModelMessage(trimmed);
        if (excluded.isPresent()) {
            out.println(AnsiStyle.red(excluded.get()));
            return;
        }

        ModelDescriptor descriptor = modelClientRegistry.describe(trimmed);
        session.setActiveModel(descriptor.name());
        out.println("Switched model to: " + formatModelDescriptor(descriptor));
        modelClientRegistry
                .missingApiKeyMessage(session.activeModel())
                .ifPresent(msg -> out.println(AnsiStyle.yellow("Warning: " + msg)));
    }

    private void printModelStatus(AgentSession session, PrintWriter out) {
        ModelDescriptor active = modelClientRegistry.describe(session.activeModel());
        out.println("Active model: " + formatModelDescriptor(active));

        Map<String, ModelConfig> configured = modelClientRegistry.configuredModels();
        List<String> availableConfigured = configured.keySet().stream()
                .filter(name -> modelClientRegistry.excludedModelMessage(name).isEmpty())
                .toList();
        if (!availableConfigured.isEmpty()) {
            out.println();
            out.println(AnsiStyle.bold("Configured models:"));
            for (String name : availableConfigured) {
                ModelDescriptor descriptor = modelClientRegistry.describe(name);
                String marker = name.equals(session.activeModel()) ? AnsiStyle.green("  * ") : "    ";
                out.println(marker + formatModelDescriptor(descriptor));
            }
        }

        List<DiscoveryResult> gatewayResults = modelClientRegistry.gatewayDiscoveryResults();
        for (DiscoveryResult result : gatewayResults) {
            out.println();
            String excludedNote = result.excludedReasons().isEmpty()
                    ? ""
                    : ", " + result.excludedReasons().size() + " excluded";
            out.println(AnsiStyle.bold("Gateway '" + result.gatewayName() + "'")
                    + AnsiStyle.gray(" (" + result.included().size() + " models" + excludedNote + "):"));
            if (result.hasError()) {
                out.println("    " + AnsiStyle.yellow("Discovery unavailable: " + result.errorMessage()));
                continue;
            }
            if (result.included().isEmpty()) {
                out.println("    " + AnsiStyle.gray("(no matching models)"));
                continue;
            }
            for (DiscoveredModel model : result.included()) {
                ModelDescriptor descriptor = modelClientRegistry.describe(model.id());
                boolean isActive = model.id().equals(session.activeModel())
                        || (!active.name().equals(model.id())
                                && model.id().equals(active.modelId())
                                && result.gatewayName().equals(active.gatewayName()));
                String marker = isActive ? AnsiStyle.green("  * ") : "    ";
                out.println(marker + formatModelDescriptor(descriptor));
            }
        }

        Path configPath = ModelClientRegistry.userConfigPath();
        String configStatus = Files.exists(configPath) ? "loaded" : "not found";
        out.println();
        out.println(AnsiStyle.gray("Config file: " + configPath + " (" + configStatus + ")"));
        String refreshHint = gatewayResults.isEmpty() ? "" : "  (or /model refresh to reload gateways)";
        out.println(AnsiStyle.gray("Switch with: /model <model-name>" + refreshHint));
    }

    private String formatModelDescriptor(ModelDescriptor descriptor) {
        StringBuilder sb = new StringBuilder();
        sb.append(AnsiStyle.boldCyan(descriptor.name()));
        if (!descriptor.name().equals(descriptor.modelId())) {
            sb.append(AnsiStyle.gray(" -> ")).append(AnsiStyle.bold(descriptor.modelId()));
        }
        String providerLabel = descriptor.provider().name().toLowerCase(Locale.ROOT);
        List<String> details = new ArrayList<>();
        details.add(providerLabel);
        if (descriptor.gatewayName() != null && !descriptor.gatewayName().isBlank()) {
            details.add(descriptor.gatewayName());
        }
        if (descriptor.baseUrl() != null && !descriptor.baseUrl().isBlank()) {
            details.add(descriptor.baseUrl());
        }
        sb.append(AnsiStyle.gray(" (" + String.join(" · ", details) + ")"));
        return sb.toString();
    }

    private void printAgentsStatus(PrintWriter out) {
        AgentsMdResolution resolution = resolveAgentsMd();
        List<AgentsMdResource> resources = resolution.resources();
        if (resources.isEmpty()) {
            out.println(AnsiStyle.yellow(
                    "No AGENTS.md detected in " + sandbox.root() + " or " + ModelClientRegistry.userConfigDir()));
            out.println(AnsiStyle.gray(
                    "Create an AGENTS.md file in your project root or ~/.tau/AGENTS.md to inject instructions."));
            out.flush();
            return;
        }

        out.println(AnsiStyle.boldGreen("AGENTS.md detected")
                + AnsiStyle.gray(" (outcome: " + resolution.outcome() + ")"));
        for (AgentsMdResource resource : resources) {
            int chars = resource.document().content().length();
            out.println("  • " + AnsiStyle.cyan(resource.location())
                    + AnsiStyle.gray(" (" + chars + " chars)"));
        }
        out.flush();
    }

    private AgentsMdResolution resolveAgentsMd() {
        return agentsMdResolver.resolve(sandbox.root());
    }

    private String formatAgentsSummary(AgentsMdResolution resolution) {
        List<AgentsMdResource> resources = resolution.resources();
        if (resources.isEmpty()) {
            return AnsiStyle.yellow("none detected");
        }
        String locations = resources.stream()
                .map(AgentsMdResource::location)
                .collect(Collectors.joining(", "));
        return AnsiStyle.green("detected") + AnsiStyle.gray(" (" + locations + ")");
    }

    static ApprovalDecision promptApprovalWithLineReader(
            String toolName, Terminal terminal, LineReader approvalReader, PrintWriter out) {
        drainPendingInput(terminal);
        String prompt = AnsiStyle.boldYellow(
                "Allow " + toolName + "? [y]es / [n]o / [a]lways (session): ");
        while (true) {
            try {
                String answer = approvalReader.readLine(prompt);
                if (answer == null) {
                    return ApprovalDecision.NO;
                }
                Optional<ApprovalDecision> decision = tryParseApproval(answer);
                if (decision.isPresent()) {
                    return decision.get();
                }
                if (!answer.trim().isEmpty()) {
                    out.println(AnsiStyle.gray("  Please enter [y]es, [n]o, or [a]lways."));
                    out.flush();
                }
            } catch (UserInterruptException | EndOfFileException ex) {
                out.println();
                out.flush();
                return ApprovalDecision.NO;
            }
        }
    }

    static ApprovalDecision promptApprovalWithReader(
            String toolName, PrintWriter out, BufferedReader in) {
        String prompt = AnsiStyle.boldYellow(
                "Allow " + toolName + "? [y]es / [n]o / [a]lways (session): ");
        while (true) {
            out.print(prompt);
            out.flush();
            try {
                String answer = in.readLine();
                if (answer == null) {
                    return ApprovalDecision.NO;
                }
                Optional<ApprovalDecision> decision = tryParseApproval(answer);
                if (decision.isPresent()) {
                    return decision.get();
                }
                if (!answer.trim().isEmpty()) {
                    out.println(AnsiStyle.gray("  Please enter [y]es, [n]o, or [a]lways."));
                    out.flush();
                }
            } catch (IOException ex) {
                return ApprovalDecision.NO;
            }
        }
    }

    static Optional<ApprovalDecision> tryParseApproval(String rawAnswer) {
        if (rawAnswer == null) {
            return Optional.empty();
        }
        String normalized = rawAnswer.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "y", "yes" -> Optional.of(ApprovalDecision.YES);
            case "n", "no" -> Optional.of(ApprovalDecision.NO);
            case "a", "always" -> Optional.of(ApprovalDecision.ALWAYS);
            default -> Optional.empty();
        };
    }

    static ApprovalDecision parseApproval(String rawAnswer) {
        return tryParseApproval(rawAnswer).orElse(ApprovalDecision.NO);
    }

    static void drainPendingInput(Terminal terminal) {
        if (terminal == null) {
            return;
        }
        String type = terminal.getType();
        if (Terminal.TYPE_DUMB.equals(type) || Terminal.TYPE_DUMB_COLOR.equals(type)) {
            return;
        }
        NonBlockingReader reader = terminal.reader();
        if (reader == null) {
            return;
        }
        Attributes previous = terminal.enterRawMode();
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
            // Best-effort flush of stale typeahead before prompting for approval
        } finally {
            terminal.setAttributes(previous);
        }
    }

    static String formatErrorMessage(Throwable ex) {
        if (ex == null) {
            return "Unknown error";
        }
        String top = ex.getMessage();
        if (top == null || top.isBlank()) {
            top = ex.getClass().getSimpleName();
        }
        String causeDetail = null;
        Throwable current = ex.getCause();
        int depth = 0;
        while (current != null && depth < 10) {
            String msg = current.getMessage();
            if (msg != null && !msg.isBlank() && !msg.equals(top)) {
                causeDetail = msg;
                if (msg.toLowerCase(Locale.ROOT).contains("timeout")) {
                    break;
                }
            }
            current = current.getCause();
            depth++;
        }
        if (causeDetail != null && !top.contains(causeDetail)) {
            return top + " (" + causeDetail + ")";
        }
        return top;
    }

    private Optional<AgentSession> resolveStartupSession(ParsedCliArgs parsed, PrintWriter out) {
        String requested = parsed.sessionId();
        if (requested == null || requested.isBlank()) {
            return Optional.of(new AgentSession(properties.model(), sandbox.root()));
        }
        if (sessionRepository instanceof FileSessionRepository fileRepo) {
            return switch (fileRepo.resolveByIdOrPrefix(requested)) {
                case SessionResolution.Found(Session found) ->
                        Optional.of(new AgentSession(
                                found.id(),
                                resolveResumedModel(found, parsed.hasExplicitModelOption()),
                                sandbox.root()));
                case SessionResolution.Ambiguous(String query, List<Session> matches) -> {
                    out.println(AnsiStyle.yellow("Ambiguous session prefix '" + query + "'. Matches:"));
                    for (Session match : matches) {
                        out.println("  " + AnsiStyle.cyan(match.id()));
                    }
                    out.flush();
                    yield Optional.empty();
                }
                case SessionResolution.NotFound(String query) -> {
                    if (!FileSessionRepository.isValidSessionId(query)) {
                        out.println(AnsiStyle.red(
                                "Invalid session ID '" + query + "': use letters, digits, '.', '_', or '-'."));
                        out.flush();
                        yield Optional.empty();
                    }
                    yield Optional.of(new AgentSession(query, properties.model(), sandbox.root()));
                }
            };
        }
        Session existing = sessionService.findById(requested);
        if (existing != null) {
            return Optional.of(new AgentSession(
                    existing.id(),
                    resolveResumedModel(existing, parsed.hasExplicitModelOption()),
                    sandbox.root()));
        }
        return Optional.of(new AgentSession(requested, properties.model(), sandbox.root()));
    }

    private String resolveResumedModel(Session session, boolean hasExplicitModelOption) {
        if (hasExplicitModelOption) {
            return properties.model();
        }
        Object savedModel = session.metadata().get("model");
        if (savedModel instanceof String modelName && !modelName.isBlank()) {
            return modelName;
        }
        return properties.model();
    }

    private String formatSessionStatus(AgentSession session) {
        String idText = AnsiStyle.cyan(shortSessionId(session.sessionId()));
        Session persisted = sessionService.findById(session.sessionId());
        if (persisted == null) {
            return idText + AnsiStyle.gray(" (new)");
        }
        int activeMessages = sessionService.getActiveMessages(session.sessionId()).size();
        int totalEvents = sessionService.getEvents(session.sessionId()).size();
        return idText + AnsiStyle.gray(" (resumed, " + activeMessages + " active messages, " + totalEvents + " events)");
    }

    private static String formatApprovalBadge(ApprovalMode mode) {
        return mode == ApprovalMode.AUTO_APPROVE
                ? AnsiStyle.boldYellow(mode.cliName())
                : AnsiStyle.boldGreen(mode.cliName());
    }

    private static String shortSessionId(String sessionId) {
        if (sessionId == null) {
            return "";
        }
        return sessionId.length() > 12 ? sessionId.substring(0, 8) : sessionId;
    }

    private void printSessions(AgentSession currentSession, PrintWriter out) {
        if (!(sessionRepository instanceof FileSessionRepository fileRepo)) {
            out.println(AnsiStyle.yellow("Session listing is only supported with the file-based session repository."));
            out.flush();
            return;
        }
        List<SessionSummary> summaries = fileRepo.listSessions();
        if (summaries.isEmpty()) {
            out.println(AnsiStyle.gray("No saved sessions yet in " + fileRepo.sessionsDirectory() + "."));
            out.flush();
            return;
        }
        out.println(AnsiStyle.bold("Saved sessions (" + summaries.size() + "):"));
        for (SessionSummary summary : summaries) {
            Session s = summary.session();
            boolean isCurrent = s.id().equals(currentSession.sessionId());
            String marker = isCurrent ? AnsiStyle.green("  * ") : "    ";
            String idLabel = AnsiStyle.cyan(shortSessionId(s.id()));
            String time = SESSION_TIME_FORMAT.format(summary.lastActivityAt());
            String compactedTag = summary.compacted() ? AnsiStyle.magenta(" [compacted]") : "";
            String workspace = s.metadata().get("workspace") instanceof String ws && !ws.isBlank()
                    ? " · " + ws
                    : "";
            String model = s.metadata().get("model") instanceof String m && !m.isBlank()
                    ? " · " + m
                    : "";
            out.println(marker
                    + idLabel
                    + AnsiStyle.gray("  " + time + "  " + summary.turnCount() + " turns (" + summary.totalEvents() + " events)")
                    + compactedTag
                    + AnsiStyle.dim(model + workspace));
        }
        out.println();
        out.println(AnsiStyle.gray("Sessions directory: " + fileRepo.sessionsDirectory()));
        out.println(AnsiStyle.gray("Resume with: /resume <session-id-or-prefix>"));
        out.flush();
    }

    AgentSession handleResumeCommand(String arg, AgentSession currentSession, PrintWriter out) {
        if (arg == null || arg.isBlank()) {
            out.println(AnsiStyle.yellow("Usage: /resume <session-id-or-prefix> (run /sessions to list saved sessions)."));
            return currentSession;
        }
        String query = arg.trim();
        if (sessionRepository instanceof FileSessionRepository fileRepo) {
            return switch (fileRepo.resolveByIdOrPrefix(query)) {
                case SessionResolution.Found(Session found) -> {
                    AgentSession resumed = buildResumedSession(found, currentSession);
                    int activeMessages = sessionService.getActiveMessages(found.id()).size();
                    int totalEvents = sessionService.getEvents(found.id()).size();
                    out.println(AnsiStyle.green("Resumed session " + shortSessionId(found.id()))
                            + AnsiStyle.gray(" (" + activeMessages + " active messages, " + totalEvents + " total events)."));
                    yield resumed;
                }
                case SessionResolution.Ambiguous(String q, List<Session> matches) -> {
                    out.println(AnsiStyle.yellow("Ambiguous session prefix '" + q + "'. Matching sessions:"));
                    for (Session match : matches) {
                        out.println("  " + AnsiStyle.cyan(match.id()));
                    }
                    yield currentSession;
                }
                case SessionResolution.NotFound(String q) -> {
                    out.println(AnsiStyle.yellow("Session not found: " + q + ". Run /sessions to list saved sessions."));
                    yield currentSession;
                }
            };
        }
        Session found = sessionService.findById(query);
        if (found == null) {
            out.println(AnsiStyle.yellow("Session not found: " + query));
            return currentSession;
        }
        AgentSession resumed = buildResumedSession(found, currentSession);
        out.println(AnsiStyle.green("Resumed session " + shortSessionId(found.id()) + "."));
        return resumed;
    }

    private AgentSession buildResumedSession(Session found, AgentSession currentSession) {
        String model = found.metadata().get("model") instanceof String saved && !saved.isBlank()
                ? saved
                : currentSession.activeModel();
        AgentSession resumed = new AgentSession(found.id(), model, sandbox.root());
        resumed.setApprovalMode(currentSession.approvalMode());
        return resumed;
    }

    void handleCompactCommand(String arg, AgentSession session, PrintWriter out) {
        Integer keepTurnsOverride = null;
        if (arg != null && !arg.isBlank()) {
            try {
                int parsed = Integer.parseInt(arg.trim());
                if (parsed <= 0) {
                    out.println(AnsiStyle.yellow("Keep-turns count must be a positive integer (e.g. /compact 4)."));
                    return;
                }
                keepTurnsOverride = parsed;
            } catch (NumberFormatException ex) {
                out.println(AnsiStyle.yellow("Usage: /compact [keep-last-turns] (e.g. /compact or /compact 4)."));
                return;
            }
        }

        CompactionProperties compaction = properties.sessions().compaction();
        String summarizerModel = compaction.hasCustomModel() ? compaction.model() : session.activeModel();
        Optional<String> missingKey = modelClientRegistry.missingApiKeyMessage(summarizerModel);
        if (missingKey.isPresent()) {
            out.println(AnsiStyle.red(missingKey.get()));
            return;
        }

        int effectiveKeepTurns = keepTurnsOverride != null ? keepTurnsOverride : compaction.keepLastTurns();
        try {
            CompactionResult result = agentLoopService.compactSession(session, keepTurnsOverride);
            if (result.isUnchanged()) {
                out.println(AnsiStyle.gray(
                        "Nothing to compact (active history is within the keep-last-"
                                + effectiveKeepTurns + "-turns window)."));
            } else {
                String savings = result.tokensEstimatedSaved() > 0
                        ? ", ~" + result.tokensEstimatedSaved() + " tokens saved"
                        : "";
                out.println(AnsiStyle.green("Compacted " + result.coveredEventCount() + " events into rolling summary")
                        + AnsiStyle.gray(" (preserved " + result.preservedEvents().size() + " events" + savings + ")."));
            }
        } catch (Exception ex) {
            out.println(AnsiStyle.red("Compaction failed: " + formatErrorMessage(ex)));
        }
    }

    static Optional<String> resolveOneShotPrompt(ParsedCliArgs parsed, Path baseDir, PrintWriter out) {
        if (parsed.promptFile() == null || parsed.promptFile().isBlank()) {
            return Optional.of(parsed.oneShotPrompt());
        }
        Path candidate = WorkspaceSandbox.expandUserHome(parsed.promptFile().trim());
        Path resolved = candidate.isAbsolute()
                ? candidate.normalize()
                : baseDir.resolve(candidate).toAbsolutePath().normalize();

        if (!Files.exists(resolved)) {
            out.println(AnsiStyle.red("Prompt file not found: " + resolved));
            out.flush();
            return Optional.empty();
        }
        if (Files.isDirectory(resolved)) {
            out.println(AnsiStyle.red("Prompt file is a directory: " + resolved));
            out.flush();
            return Optional.empty();
        }
        String fileContent;
        try {
            fileContent = Files.readString(resolved, StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            out.println(AnsiStyle.red("Failed to read prompt file '" + resolved + "': " + ex.getMessage()));
            out.flush();
            return Optional.empty();
        }
        if (fileContent.isEmpty() && parsed.oneShotPrompt().isEmpty()) {
            out.println(AnsiStyle.red("Prompt file is empty: " + resolved));
            out.flush();
            return Optional.empty();
        }
        if (parsed.oneShotPrompt().isEmpty()) {
            return Optional.of(fileContent);
        }
        if (fileContent.isEmpty()) {
            return Optional.of(parsed.oneShotPrompt());
        }
        return Optional.of(fileContent + "\n\n" + parsed.oneShotPrompt());
    }

    static ParsedCliArgs parseCliArgs(String... args) {
        if (args == null || args.length == 0) {
            return new ParsedCliArgs(null, null, "", false, null);
        }
        String sessionId = null;
        String promptFile = null;
        boolean explicitModel = false;
        boolean afterDoubleDash = false;
        List<String> promptParts = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null) {
                continue;
            }
            if (afterDoubleDash) {
                promptParts.add(arg);
                continue;
            }
            if ("--".equals(arg)) {
                afterDoubleDash = true;
                continue;
            }
            if ("-f".equals(arg) || "--file".equals(arg)) {
                if (i + 1 >= args.length || args[i + 1] == null || args[i + 1].isBlank()) {
                    return new ParsedCliArgs(
                            sessionId, null, "", explicitModel, "Missing file path for " + arg + ".");
                }
                promptFile = args[++i].trim();
                continue;
            }
            if (arg.startsWith("-f=")) {
                String val = arg.substring("-f=".length()).trim();
                if (val.isEmpty()) {
                    return new ParsedCliArgs(
                            sessionId, null, "", explicitModel, "Missing file path for -f.");
                }
                promptFile = val;
                continue;
            }
            if (arg.startsWith("--file=")) {
                String val = arg.substring("--file=".length()).trim();
                if (val.isEmpty()) {
                    return new ParsedCliArgs(
                            sessionId, null, "", explicitModel, "Missing file path for --file.");
                }
                promptFile = val;
                continue;
            }
            if (arg.startsWith("--session=")) {
                String val = arg.substring("--session=".length()).trim();
                if (!val.isEmpty()) {
                    sessionId = val;
                }
                continue;
            }
            if ("--session".equals(arg)) {
                if (i + 1 < args.length && args[i + 1] != null) {
                    String val = args[++i].trim();
                    if (!val.isEmpty()) {
                        sessionId = val;
                    }
                }
                continue;
            }
            if (arg.startsWith("--tau.model=")) {
                explicitModel = true;
                continue;
            }
            if (arg.startsWith("--")) {
                continue;
            }
            promptParts.add(arg);
        }
        String prompt = String.join(" ", promptParts).trim();
        return new ParsedCliArgs(sessionId, promptFile, prompt, explicitModel, null);
    }

    private static Terminal createTerminal() throws IOException {
        try {
            return TerminalBuilder.builder()
                    .system(true)
                    .jansi(false)
                    .build();
        } catch (Exception ex) {
            return TerminalBuilder.builder()
                    .dumb(true)
                    .build();
        }
    }

    private static Path resolveHistoryFile() {
        Path historyFile = ModelClientRegistry.userConfigDir().resolve("history");
        try {
            Path parent = historyFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException ignored) {
            // JLine will degrade gracefully if history directory is not writable
        }
        return historyFile;
    }
}
