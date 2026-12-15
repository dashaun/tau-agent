package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tau.agent.AgentLoopService;
import dev.tau.agent.AgentSession;
import dev.tau.agent.AgentSession.ApprovalMode;
import dev.tau.agent.ToolApprovalHandler.ApprovalDecision;
import dev.tau.cli.TauReplRunner.ParsedCliArgs;
import dev.tau.config.ModelClientRegistry;
import dev.tau.config.SessionProperties;
import dev.tau.config.SessionProperties.CompactionProperties;
import dev.tau.config.TauProperties;
import dev.tau.session.FileSessionRepository;
import dev.tau.tools.CodingTools;
import dev.tau.tools.WorkspaceSandbox;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.AttributedString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.support.ToolCallbacks;
import tools.jackson.databind.json.JsonMapper;

class TauReplRunnerTests {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    void tryParseApprovalOnlyAcceptsExplicitYesNoOrAlways() {
        assertThat(TauReplRunner.tryParseApproval("y")).contains(ApprovalDecision.YES);
        assertThat(TauReplRunner.tryParseApproval(" YES ")).contains(ApprovalDecision.YES);
        assertThat(TauReplRunner.tryParseApproval("n")).contains(ApprovalDecision.NO);
        assertThat(TauReplRunner.tryParseApproval("No")).contains(ApprovalDecision.NO);
        assertThat(TauReplRunner.tryParseApproval("a")).contains(ApprovalDecision.ALWAYS);
        assertThat(TauReplRunner.tryParseApproval("always")).contains(ApprovalDecision.ALWAYS);

        assertThat(TauReplRunner.tryParseApproval("")).isEmpty();
        assertThat(TauReplRunner.tryParseApproval("   ")).isEmpty();
        assertThat(TauReplRunner.tryParseApproval("maybe")).isEmpty();
        assertThat(TauReplRunner.tryParseApproval(null)).isEmpty();
    }

    @Test
    void promptApprovalWithReaderIgnoresBlankLinesRepromptsAndReturnsNoOnEof() {
        StringWriter out = new StringWriter();
        ApprovalDecision decision = TauReplRunner.promptApprovalWithReader(
                "bash", new PrintWriter(out, true), new BufferedReader(new StringReader("\n   \ntypo\ny\n")));

        assertThat(decision).isEqualTo(ApprovalDecision.YES);
        assertThat(out.toString()).contains("Please enter [y]es, [n]o, or [a]lways.");

        ApprovalDecision eofDecision = TauReplRunner.promptApprovalWithReader(
                "bash", new PrintWriter(new StringWriter(), true), new BufferedReader(new StringReader("\n")));
        assertThat(eofDecision).isEqualTo(ApprovalDecision.NO);
    }

    @Test
    void promptApprovalWithLineReaderIgnoresStaleBlankLinesBeforeAcceptingYes() throws IOException {
        byte[] input = "\n\nmaybe\ny\n".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Terminal terminal = new DumbTerminal(
                "tau-test", Terminal.TYPE_DUMB, new ByteArrayInputStream(input), output, StandardCharsets.UTF_8)) {
            LineReader approvalReader = LineReaderBuilder.builder()
                    .terminal(terminal)
                    .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                    .build();
            approvalReader.setVariable(LineReader.HISTORY_SIZE, 0);

            ApprovalDecision decision = TauReplRunner.promptApprovalWithLineReader(
                    "bash", terminal, approvalReader, terminal.writer());

            assertThat(decision).isEqualTo(ApprovalDecision.YES);
            assertThat(output.toString(StandardCharsets.UTF_8))
                    .contains("Please enter [y]es, [n]o, or [a]lways.");
        }
    }

    @Test
    void formatErrorMessageIncludesTimeoutRootCause() {
        SocketException socketClosed = new SocketException("Socket closed");
        InterruptedIOException timeout = new InterruptedIOException("timeout");
        timeout.initCause(socketClosed);
        RuntimeException streamFailed = new RuntimeException("Stream failed", timeout);

        assertThat(TauReplRunner.formatErrorMessage(streamFailed)).isEqualTo("Stream failed (timeout)");
    }

    @Test
    void approvalSlashCommandDefaultsToAutoApproveAndSwitchesToAskAlways() {
        AgentSession session = new AgentSession("claude-sonnet-4-6", Path.of("."));
        assertThat(session.approvalMode()).isEqualTo(ApprovalMode.AUTO_APPROVE);

        assertThat(runApprovalCommand("", session)).contains("Approval mode:").contains("auto-approve");
        assertThat(runApprovalCommand("ask-always", session)).contains("ask-always");
        assertThat(session.approvalMode()).isEqualTo(ApprovalMode.ASK_ALWAYS);

        session.allowAlways("bash");
        assertThat(runApprovalCommand("", session)).contains("Session-allowed tools: bash");

        assertThat(runApprovalCommand("auto-approve", session)).contains("auto-approve");
        assertThat(session.approvalMode()).isEqualTo(ApprovalMode.AUTO_APPROVE);

        runApprovalCommand("ask-always", session);
        assertThat(session.isAlwaysAllowed("bash")).isFalse();

        assertThat(runApprovalCommand("yolo", session)).contains("Unknown approval mode: yolo");
        assertThat(session.approvalMode()).isEqualTo(ApprovalMode.ASK_ALWAYS);
    }

    @Test
    void parseCliArgsExtractsSessionFlagFileFlagAndOneShotPrompt() {
        ParsedCliArgs withEquals =
                TauReplRunner.parseCliArgs("--session=abc123", "--tau.model=ollama-qwen", "explain", "pom.xml");
        assertThat(withEquals.sessionId()).isEqualTo("abc123");
        assertThat(withEquals.promptFile()).isNull();
        assertThat(withEquals.oneShotPrompt()).isEqualTo("explain pom.xml");
        assertThat(withEquals.hasExplicitModelOption()).isTrue();
        assertThat(withEquals.parseError()).isNull();

        ParsedCliArgs withSpace = TauReplRunner.parseCliArgs("--session", "my-session", "hello");
        assertThat(withSpace.sessionId()).isEqualTo("my-session");
        assertThat(withSpace.oneShotPrompt()).isEqualTo("hello");
        assertThat(withSpace.hasExplicitModelOption()).isFalse();

        ParsedCliArgs shortFileFlag = TauReplRunner.parseCliArgs("-f", "prompt.md");
        assertThat(shortFileFlag.promptFile()).isEqualTo("prompt.md");
        assertThat(shortFileFlag.oneShotPrompt()).isEmpty();

        ParsedCliArgs longFileFlag = TauReplRunner.parseCliArgs("--file=prompt.md", "--session=s1", "extra");
        assertThat(longFileFlag.promptFile()).isEqualTo("prompt.md");
        assertThat(longFileFlag.sessionId()).isEqualTo("s1");
        assertThat(longFileFlag.oneShotPrompt()).isEqualTo("extra");

        assertThat(TauReplRunner.parseCliArgs("-f").parseError()).contains("Missing file path");
        assertThat(TauReplRunner.parseCliArgs("--session=resume-me").oneShotPrompt()).isEmpty();
    }

    @Test
    void resolveOneShotPromptLoadsPromptFileAndValidatesErrors(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("prompt.md"), "# Task\nExplain pom.xml\n", StandardCharsets.UTF_8);

        PrintWriter silent = new PrintWriter(new StringWriter(), true);
        assertThat(TauReplRunner.resolveOneShotPrompt(TauReplRunner.parseCliArgs("-f", "prompt.md"), tempDir, silent))
                .contains("# Task\nExplain pom.xml");
        assertThat(TauReplRunner.resolveOneShotPrompt(
                TauReplRunner.parseCliArgs("-f", "prompt.md", "Keep it short."), tempDir, silent))
                .contains("# Task\nExplain pom.xml\n\nKeep it short.");

        StringWriter missingOut = new StringWriter();
        assertThat(TauReplRunner.resolveOneShotPrompt(
                TauReplRunner.parseCliArgs("-f", "does-not-exist.md"), tempDir, new PrintWriter(missingOut, true)))
                .isEmpty();
        assertThat(missingOut.toString()).contains("Prompt file not found");

        Files.writeString(tempDir.resolve("empty.md"), "   \n", StandardCharsets.UTF_8);
        StringWriter emptyOut = new StringWriter();
        assertThat(TauReplRunner.resolveOneShotPrompt(
                TauReplRunner.parseCliArgs("-f", "empty.md"), tempDir, new PrintWriter(emptyOut, true)))
                .isEmpty();
        assertThat(emptyOut.toString()).contains("Prompt file is empty");

        Path subDir = Files.createDirectory(tempDir.resolve("subdir"));
        StringWriter dirOut = new StringWriter();
        assertThat(TauReplRunner.resolveOneShotPrompt(
                TauReplRunner.parseCliArgs("-f", subDir.toString()), tempDir, new PrintWriter(dirOut, true)))
                .isEmpty();
        assertThat(dirOut.toString()).contains("Prompt file is a directory");
    }

    @Test
    void resumeAndCompactCommandsWorkAgainstFileSessionRepository(@TempDir Path tempDir) {
        RunnerFixture fixture = RunnerFixture.withFileRepo(tempDir, "Compacted summary.");
        fixture.sessionService.create(CreateSessionRequest.builder()
                .id("feat-12345678")
                .metadata("workspace", tempDir.toString())
                .metadata("model", "claude-sonnet-4-6")
                .build());
        for (int i = 1; i <= 4; i++) {
            fixture.sessionService.appendMessage("feat-12345678", new UserMessage("Q" + i));
            fixture.sessionService.appendMessage("feat-12345678", new AssistantMessage("A" + i));
        }

        AgentSession current = new AgentSession("claude-sonnet-4-6", tempDir);
        StringWriter resumeOut = new StringWriter();
        AgentSession resumed = fixture.runner.handleResumeCommand("feat-123", current, new PrintWriter(resumeOut, true));

        assertThat(resumed.sessionId()).isEqualTo("feat-12345678");
        assertThat(resumeOut.toString()).contains("Resumed session").contains("8 active messages");

        StringWriter compactOut = new StringWriter();
        fixture.runner.handleCompactCommand("2", resumed, new PrintWriter(compactOut, true));
        assertThat(compactOut.toString()).contains("Compacted 4 events into rolling summary");
    }

    @Test
    void buildFooterStateAndFullScreenHeaderExposeMetadataAndStyling(@TempDir Path tempDir) {
        RunnerFixture fixture = RunnerFixture.inMemory(tempDir);
        fixture.sessionService.create(CreateSessionRequest.builder()
                .id("sess-abcdef123456")
                .metadata("workspace", tempDir.toString())
                .metadata("model", "claude-sonnet-4-6")
                .build());
        fixture.sessionService.appendMessage("sess-abcdef123456", new UserMessage("a".repeat(400)));

        AgentSession session = new AgentSession("sess-abcdef123456", "claude-sonnet-4-6", tempDir);
        session.setApprovalMode(ApprovalMode.ASK_ALWAYS);

        FooterState estimatedFooter = fixture.runner.buildFooterState(session);
        assertThat(estimatedFooter.modelName()).isEqualTo("claude-sonnet-4-6");
        assertThat(estimatedFooter.contextTokensUsed()).isEqualTo(100L);
        assertThat(estimatedFooter.contextWindowTokens()).isEqualTo(200_000);
        assertThat(estimatedFooter.cwd()).isEqualTo(fixture.sandbox.root());
        assertThat(estimatedFooter.sessionId()).isEqualTo("sess-abcdef123456");
        assertThat(estimatedFooter.approvalMode()).isEqualTo(ApprovalMode.ASK_ALWAYS);

        session.setLastReportedContextTokens(50_000L);
        FooterState reportedFooter = fixture.runner.buildFooterState(session);
        assertThat(reportedFooter.contextTokensUsed()).isEqualTo(50_000L);
        assertThat(reportedFooter.contextPercent()).isEqualTo(25);

        StringWriter headerOut = new StringWriter();
        fixture.runner.printFullScreenHeader(session, new PrintWriter(headerOut, true));
        String header = headerOut.toString();
        String plainHeader = AttributedString.fromAnsi(header).toString();
        assertThat(header).contains(AnsiStyle.SPRING_GREEN).contains(AnsiStyle.SPRING_GREEN_SHADOW);
        assertThat(plainHeader)
                .contains(TauReplRunner.LOGO_LINES[0])
                .contains("Esc cancel")
                .contains("send queued now");
        String version = TauCliOptions.version();
        if (!"unknown".equals(version)) {
            assertThat(header).contains("v" + version);
        }

        assertThat(TauReplRunner.formatUserInputLine("hello world"))
                .contains(AnsiStyle.boldSpringGreen("tau"))
                .contains(AnsiStyle.springGreen("hello world"))
                .endsWith(AnsiStyle.RESET);
        assertThat(TauReplRunner.formatUserInputLine("line one\nline two"))
                .contains(AnsiStyle.springGreen("line one") + "\n" + AnsiStyle.springGreen("line two"));
    }

    @Test
    void toolsSlashCommandTogglesPaneAndReplayLoadsPreviousSessionHistory(@TempDir Path tempDir)
            throws IOException {
        RunnerFixture fixture = RunnerFixture.inMemory(tempDir);
        fixture.sessionService.create(CreateSessionRequest.builder()
                .id("hist-12345678")
                .metadata("workspace", tempDir.toString())
                .metadata("model", "claude-sonnet-4-6")
                .build());
        fixture.sessionService.appendMessage("hist-12345678", new UserMessage("Check pom.xml"));
        fixture.sessionService.appendMessage(
                "hist-12345678",
                AssistantMessage.builder()
                        .content("Inspecting now.")
                        .toolCalls(List.of(
                                new AssistantMessage.ToolCall("c1", "function", "readFile", "{\"path\":\"pom.xml\"}"),
                                new AssistantMessage.ToolCall("c2", "function", "writeFile", "{\"path\":\"out.txt\"}")))
                        .build());
        fixture.sessionService.appendMessage("hist-12345678", new AssistantMessage("All checked."));

        AgentSession session = new AgentSession("hist-12345678", "claude-sonnet-4-6", tempDir);
        FooterState footer = fixture.runner.buildFooterState(session);

        try (Terminal terminal = new DumbTerminal(
                        "tau-test",
                        "xterm-256color",
                        new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(),
                        StandardCharsets.UTF_8);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            terminal.setSize(new Size(120, 24));
            ui.open();

            fixture.runner.replaySessionHistory(session, ui.outputWriter(), ui);
            assertThat(ui.isToolPaneOpen()).isFalse();
            assertThat(ui.toolCallCount()).isEqualTo(2);

            String hidden = ui.composeFrame(120, 24, footer).lines().stream()
                    .map(Object::toString)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(hidden)
                    .contains("Previous conversation")
                    .contains("Check pom.xml")
                    .contains("Inspecting now.")
                    .contains("● ▶")
                    .contains("All checked.");

            PrintWriter cmdWriter = new PrintWriter(new StringWriter(), true);
            TauReplRunner.handleToolsPaneCommand("open", ui, cmdWriter);
            assertThat(ui.isToolPaneOpen()).isTrue();
            String open = ui.composeFrame(120, 24, footer).lines().stream()
                    .map(Object::toString)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(open).contains("Reading pom.xml...").contains("writeFile");

            TauReplRunner.handleToolsPaneCommand("clear", ui, cmdWriter);
            assertThat(ui.toolCallCount()).isZero();

            TauReplRunner.handleToolsPaneCommand("close", ui, cmdWriter);
            assertThat(ui.isToolPaneOpen()).isFalse();

            TauReplRunner.handleToolsPaneCommand("", ui, cmdWriter);
            assertThat(ui.isToolPaneOpen()).isTrue();
        }
    }

    private static String runApprovalCommand(String arg, AgentSession session) {
        StringWriter out = new StringWriter();
        TauReplRunner.handleApprovalCommand(arg, session, new PrintWriter(out, true));
        return out.toString();
    }

    private record RunnerFixture(
            WorkspaceSandbox sandbox, SessionService sessionService, TauReplRunner runner) {

        static RunnerFixture inMemory(Path tempDir) {
            return create(tempDir, InMemorySessionRepository.builder().build(), "ok");
        }

        static RunnerFixture withFileRepo(Path tempDir, String summaryReply) {
            return create(tempDir, new FileSessionRepository(tempDir.resolve("sessions"), JSON_MAPPER), summaryReply);
        }

        private static RunnerFixture create(Path tempDir, SessionRepository repo, String summaryReply) {
            SessionService sessionService = DefaultSessionService.builder()
                    .sessionRepository(repo)
                    .build();
            ChatModel stubModel = prompt ->
                    new ChatResponse(List.of(new Generation(new AssistantMessage(summaryReply))));
            TauProperties properties = new TauProperties(
                    "claude-sonnet-4-6",
                    tempDir.toString(),
                    10,
                    10,
                    10_000,
                    500,
                    100,
                    Map.of(),
                    List.of(),
                    new SessionProperties(
                            tempDir.resolve("sessions").toString(),
                            new CompactionProperties(true, 20, 2, 0, 1, "")));
            WorkspaceSandbox sandbox = new WorkspaceSandbox(tempDir);
            CodingTools codingTools = new CodingTools(sandbox, properties);
            ModelClientRegistry registry =
                    ModelClientRegistry.forSingleClient(ChatClient.builder(stubModel).build(), stubModel, properties);
            AgentLoopService loopService = new AgentLoopService(
                    registry, sessionService, List.of(ToolCallbacks.from(codingTools)), JSON_MAPPER, sandbox, properties);
            TauReplRunner runner = new TauReplRunner(
                    loopService, null, sandbox, properties, registry, sessionService, repo);
            return new RunnerFixture(sandbox, sessionService, runner);
        }
    }
}
