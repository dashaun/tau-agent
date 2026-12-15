package dev.tau.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tau.agent.ToolApprovalHandler.ApprovalDecision;
import dev.tau.cli.AnsiStyle;
import dev.tau.config.ModelClientRegistry;
import dev.tau.config.ModelConfig;
import dev.tau.config.SessionProperties;
import dev.tau.config.SessionProperties.CompactionProperties;
import dev.tau.config.TauProperties;
import dev.tau.session.FileSessionRepository;
import dev.tau.tools.CodingTools;
import dev.tau.tools.WorkspaceSandbox;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.autoconfigure.agents.advisor.AgentsMdSystemAdvisor;
import org.springframework.ai.autoconfigure.agents.parser.AgentsMdDocument;
import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

class AgentLoopServiceTests {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final ToolApprovalHandler APPROVE_ALL = (tool, args) -> ApprovalDecision.YES;

    @TempDir
    Path tempDir;

    private WorkspaceSandbox sandbox;
    private SessionService sessionService;
    private CodingTools codingTools;
    private List<ToolCallback> toolCallbacks;
    private TauProperties properties;

    @BeforeEach
    void setUp() throws IOException {
        Files.writeString(tempDir.resolve("README.txt"), "Hello from workspace!");
        this.properties = props("claude-sonnet-4-6", 10, Map.of(), SessionProperties.defaults());
        this.sandbox = new WorkspaceSandbox(tempDir);
        this.codingTools = new CodingTools(sandbox, properties);
        this.toolCallbacks = List.of(ToolCallbacks.from(codingTools));
        this.sessionService = DefaultSessionService.builder()
                .sessionRepository(InMemorySessionRepository.builder().build())
                .build();
    }

    @Test
    void autoExecutesReadOnlyToolInjectsAgentsMdAndNeverSetsSamplingParams() {
        List<Prompt> recordedPrompts = new ArrayList<>();
        AtomicInteger callIndex = new AtomicInteger(0);

        ChatModel stubModel = streamingModel(prompt -> {
            recordedPrompts.add(prompt);
            if (callIndex.getAndIncrement() == 0) {
                return toolCallFlux("Let me inspect README.txt.", toolCall("call_1", "readFile", "{\"path\":\"README.txt\"}"));
            }
            return Flux.just(textResponse("The file says: "), textResponse("Hello from workspace!"));
        });

        AgentLoopService loopService = createLoopService(stubModel, "# Custom Rule\nAlways be concise.");
        AgentSession session = new AgentSession("claude-sonnet-4-6", sandbox.root());
        AtomicInteger approvalPrompts = new AtomicInteger(0);

        StringWriter sw = new StringWriter();
        loopService.runTurn(session, "Read README.txt", (tool, args) -> {
            approvalPrompts.incrementAndGet();
            return ApprovalDecision.YES;
        }, new PrintWriter(sw, true));

        assertThat(approvalPrompts.get()).isZero();
        assertThat(recordedPrompts).hasSize(2);
        String expectedReadOnlyLine = AnsiStyle.cyan("● Reading README.txt...")
                + " "
                + AnsiStyle.gray("{\"path\":\"README.txt\"}");
        assertThat(sw.toString())
                .contains(expectedReadOnlyLine)
                .contains("The file says: Hello from workspace!");

        Prompt firstPrompt = recordedPrompts.getFirst();
        String systemText = firstPrompt.getInstructions().stream()
                .filter(SystemMessage.class::isInstance)
                .map(Message::getText)
                .findFirst()
                .orElse("");
        assertThat(systemText).contains("Always be concise.");

        ChatOptions options = firstPrompt.getOptions();
        assertThat(options).isNotNull();
        assertThat(options.getModel()).isEqualTo("claude-sonnet-4-6");
        assertThat(options.getTemperature()).isNull();
        assertThat(options.getTopP()).isNull();
        assertThat(options.getTopK()).isNull();

        List<Message> storedMessages = sessionService.getActiveMessages(session.sessionId());
        assertThat(storedMessages).hasSize(4); // User -> Assistant(toolCall) -> ToolResponse -> Assistant(final)
        ToolResponseMessage readToolMsg = (ToolResponseMessage) storedMessages.get(2);
        assertThat(readToolMsg.getResponses().getFirst().responseData()).contains("Hello from workspace!");
    }

    @Test
    void approvalModesAlwaysCacheAndSessionResetLifecycle() {
        AtomicInteger callIndex = new AtomicInteger(0);

        ChatModel stubModel = streamingModel(prompt -> switch (callIndex.getAndIncrement()) {
            case 0 -> toolCallFlux(null, toolCall("c1", "writeFile", "{\"path\":\"auto.txt\",\"content\":\"auto\"}"));
            case 1 -> textFlux("Auto written.");
            case 2 -> toolCallFlux(null, toolCall("c2", "writeFile", "{\"path\":\"a.txt\",\"content\":\"A\"}"));
            case 3 -> toolCallFlux(null, toolCall("c3", "writeFile", "{\"path\":\"b.txt\",\"content\":\"B\"}"));
            case 4 -> textFlux("Both written.");
            case 5 -> toolCallFlux(null, toolCall("c4", "writeFile", "{\"path\":\"declined.txt\",\"content\":\"no\"}"));
            default -> {
                assertThat(((ToolResponseMessage) prompt.getInstructions().getLast()).getResponses().getFirst().responseData())
                        .contains("User declined execution");
                yield textFlux("Declined.");
            }
        });

        AgentLoopService loopService = createLoopService(stubModel, "# Rules");
        AgentSession session = new AgentSession("claude-sonnet-4-6", sandbox.root());
        assertThat(session.approvalMode()).isEqualTo(AgentSession.ApprovalMode.AUTO_APPROVE);

        // 1. Default auto-approve skips prompts
        AtomicInteger promptCount = new AtomicInteger(0);
        StringWriter autoOut = new StringWriter();
        loopService.runTurn(session, "Write auto.txt", (t, a) -> {
            promptCount.incrementAndGet();
            return ApprovalDecision.NO;
        }, new PrintWriter(autoOut, true));
        assertThat(promptCount.get()).isZero();
        assertThat(Files.exists(tempDir.resolve("auto.txt"))).isTrue();
        assertThat(autoOut.toString()).contains("(auto-approved)").contains("Auto written.");

        // 2. Ask-always with ALWAYS decision prompts once and caches for second call
        session.setApprovalMode(AgentSession.ApprovalMode.ASK_ALWAYS);
        StringWriter alwaysOut = new StringWriter();
        loopService.runTurn(session, "Write a and b", (t, a) -> {
            promptCount.incrementAndGet();
            return ApprovalDecision.ALWAYS;
        }, new PrintWriter(alwaysOut, true));
        assertThat(promptCount.get()).isEqualTo(1);
        assertThat(Files.exists(tempDir.resolve("a.txt"))).isTrue();
        assertThat(Files.exists(tempDir.resolve("b.txt"))).isTrue();
        assertThat(session.isAlwaysAllowed("writeFile")).isTrue();

        // 3. Re-setting ask-always clears cached allowances and prompts again
        session.setApprovalMode(AgentSession.ApprovalMode.ASK_ALWAYS);
        assertThat(session.isAlwaysAllowed("writeFile")).isFalse();
        StringWriter askOut = new StringWriter();
        loopService.runTurn(session, "Write declined.txt", (t, a) -> {
            promptCount.incrementAndGet();
            return ApprovalDecision.NO;
        }, new PrintWriter(askOut, true));
        assertThat(promptCount.get()).isEqualTo(2);
        assertThat(Files.exists(tempDir.resolve("declined.txt"))).isFalse();
        assertThat(askOut.toString()).contains("Tool call: writeFile", "User declined writeFile", "Declined.");

        // 4. Resetting session creates a fresh empty session back in default auto-approve mode
        AgentSession reset = loopService.resetSession(session);
        assertThat(reset.sessionId()).isNotEqualTo(session.sessionId());
        assertThat(reset.approvalMode()).isEqualTo(AgentSession.ApprovalMode.AUTO_APPROVE);
        assertThat(reset.isAlwaysAllowed("writeFile")).isFalse();
        assertThat(sessionService.getActiveMessages(reset.sessionId())).isEmpty();
    }

    @Test
    void compactsSessionAutomaticallyWithRecursiveSummarizationAndNoSamplingParams() {
        List<Prompt> summarizerPrompts = new ArrayList<>();
        AtomicInteger summaryCount = new AtomicInteger(0);

        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                summarizerPrompts.add(prompt);
                return textResponse("Rolling summary pass " + summaryCount.incrementAndGet() + ".");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return textFlux("Reply ok.");
            }
        };

        TauProperties turnTriggerProps = props(
                "claude-sonnet-4-6",
                10,
                Map.of(),
                new SessionProperties(
                        tempDir.resolve("sessions").toString(),
                        new CompactionProperties(true, 3, 2, 0, 1, "", 0)));
        AgentLoopService loopService = createCompactionLoopService(model, turnTriggerProps);

        AgentSession session = new AgentSession("claude-sonnet-4-6", sandbox.root());
        StringWriter out = new StringWriter();
        PrintWriter writer = new PrintWriter(out, true);

        // Turn 4 exceeds maxTurns=3 -> TurnCountTrigger fires
        for (int i = 1; i <= 4; i++) {
            loopService.runTurn(session, "User turn " + i, APPROVE_ALL, writer);
        }

        assertThat(summaryCount.get()).isEqualTo(1);
        assertThat(out.toString()).contains("compacted 4 events into rolling summary");
        assertThat(sessionService.getEvents(session.sessionId(), EventFilter.all()))
                .anyMatch(e -> EventType.COMPACTION.equals(e.getType()));

        Prompt firstSummaryPrompt = summarizerPrompts.getFirst();
        assertThat(firstSummaryPrompt.getOptions().getModel()).isEqualTo("claude-sonnet-4-6");
        assertThat(firstSummaryPrompt.getOptions().getTemperature()).isNull();
        assertThat(firstSummaryPrompt.getOptions().getTopP()).isNull();
        assertThat(firstSummaryPrompt.getOptions().getTopK()).isNull();

        // Second compaction pass recursively includes prior summary
        loopService.runTurn(session, "User turn 5", APPROVE_ALL, writer);
        CompactionResult manual = loopService.compactSession(session, 1);
        assertThat(manual.isUnchanged()).isFalse();
        assertThat(summaryCount.get()).isEqualTo(2);

        String secondSummaryInput = summarizerPrompts.get(1).getInstructions().stream()
                .map(Message::getText)
                .reduce("", (a, b) -> a + "\n" + b);
        assertThat(secondSummaryInput)
                .contains("=== PRIOR SUMMARY ===")
                .contains("Rolling summary pass 1.");
        assertThat(sessionService.getActiveMessages(session.sessionId()))
                .extracting(Message::getText)
                .contains("Rolling summary pass 2.", "User turn 5");

        // Optional TokenCountTrigger fires alongside TurnCountTrigger via CompositeCompactionTrigger
        TauProperties tokenTriggerProps = props(
                "claude-sonnet-4-6",
                10,
                Map.of(),
                new SessionProperties(
                        tempDir.resolve("sessions").toString(),
                        new CompactionProperties(true, 100, 1, 10, 1, "", 0)));
        AgentLoopService tokenLoopService = createCompactionLoopService(model, tokenTriggerProps);
        AgentSession tokenSession = new AgentSession("claude-sonnet-4-6", sandbox.root());
        int summariesBefore = summaryCount.get();
        tokenLoopService.runTurn(tokenSession, "First longer user prompt to exceed tiny token threshold",
                APPROVE_ALL, new PrintWriter(new StringWriter(), true));
        tokenLoopService.runTurn(tokenSession, "Second user prompt triggering token compaction",
                APPROVE_ALL, new PrintWriter(new StringWriter(), true));
        assertThat(summaryCount.get()).isGreaterThan(summariesBefore);
    }

    @Test
    void compactsAutomaticallyWhenContextReachesSeventyPercentFull() {
        AtomicInteger turnCall = new AtomicInteger(0);
        AtomicInteger summaryCount = new AtomicInteger(0);

        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                summaryCount.incrementAndGet();
                return textResponse("Compacted at 70%.");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                int call = turnCall.incrementAndGet();
                // Context window is 10,000 tokens -> 70% threshold is 7,000 tokens
                int totalTokens = call == 1 ? 6_900 : 7_000;
                return Flux.just(usageResponse("Reply " + call, totalTokens - 100, 100, totalTokens));
            }
        };

        TauProperties seventyPctProps = props(
                "claude-test", 10, Map.of("claude-test", modelWithWindow("claude-test", 10_000)),
                SessionProperties.defaults());
        AgentLoopService loopService = createCompactionLoopService(model, seventyPctProps);
        AgentSession session = new AgentSession("claude-test", sandbox.root());
        StringWriter out = new StringWriter();
        PrintWriter writer = new PrintWriter(out, true);

        // Turn 1: 69% full -> must NOT compact
        loopService.runTurn(session, "Turn 1 prompt", APPROVE_ALL, writer);
        assertThat(summaryCount.get()).isZero();
        assertThat(session.lastReportedContextTokens()).isEqualTo(6_900L);

        // Turn 2: 70% full -> MUST compact (falling back from keepLastTurns=6 to 1 since only 2 turns exist)
        loopService.runTurn(session, "Turn 2 prompt", APPROVE_ALL, writer);
        assertThat(summaryCount.get()).isEqualTo(1);
        assertThat(out.toString()).contains("compacted").contains("rolling summary");
        assertThat(session.lastReportedContextTokens()).isEqualTo(-1L);
        assertThat(loopService.estimateContextTokens(session)).isLessThan(7_000L);
        assertThat(sessionService.getActiveMessages(session.sessionId()))
                .extracting(Message::getText)
                .contains("Compacted at 70%.", "Turn 2 prompt");
    }

    @Test
    void compactsWithinSingleLongToolTurnAtSeventyPercentUsingEstimatedTokens() throws IOException {
        Files.writeString(tempDir.resolve("big.txt"), "A".repeat(600));
        AtomicInteger streamCall = new AtomicInteger(0);
        AtomicInteger summaryCount = new AtomicInteger(0);

        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                summaryCount.incrementAndGet();
                return textResponse("Compact intra-turn summary.");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                int idx = streamCall.getAndIncrement();
                if (idx < 3) {
                    return toolCallFlux(null, toolCall("call_" + idx, "readFile", "{\"path\":\"big.txt\"}"));
                }
                return textFlux("Finished.");
            }
        };

        // 400-token context window -> 70% threshold is 280 tokens (~1120 chars; 2 reads exceed 280 tokens)
        TauProperties tinyWindowProps = props(
                "local-128k", 10, Map.of("local-128k", modelWithWindow("local-128k", 400)),
                SessionProperties.defaults());
        AgentLoopService loopService = createCompactionLoopService(model, tinyWindowProps);

        AgentSession session = new AgentSession("local-128k", sandbox.root());
        List<Long> observedTokens = new ArrayList<>();
        ToolExecutionListener observer = new ToolExecutionListener() {
            @Override
            public void onReadOnlyToolStart(String toolName, String summary, String formattedArgs) {
                observedTokens.add(loopService.estimateContextTokens(session));
            }
        };

        StringWriter out = new StringWriter();
        loopService.runTurn(session, "Inspect big.txt repeatedly", APPROVE_ALL, new PrintWriter(out, true), observer);

        assertThat(observedTokens).hasSize(3);
        assertThat(observedTokens.get(1)).isGreaterThan(observedTokens.get(0));
        assertThat(summaryCount.get()).isGreaterThanOrEqualTo(1);
        assertThat(out.toString()).contains("compacted").contains("Finished.");
        assertThat(loopService.estimateContextTokens(session)).isLessThan(400L);
    }

    @Test
    void enforcesMaxTurnsLimitAndAllowsUnlimitedWhenZeroOrNegative() {
        AtomicInteger unlimitedCalls = new AtomicInteger(0);
        int toolCallTurns = 26;
        ChatModel unlimitedModel = streamingModel(prompt -> {
            int idx = unlimitedCalls.getAndIncrement();
            if (idx < toolCallTurns) {
                return toolCallFlux(null, toolCall("call_" + idx, "readFile", "{\"path\":\"README.txt\"}"));
            }
            return textFlux("Completed after 26 tool turns.");
        });

        TauProperties unlimitedProps = props("claude-sonnet-4-6", 0, Map.of(), SessionProperties.defaults());
        assertThat(unlimitedProps.maxTurns()).isZero();
        assertThat(props("claude-sonnet-4-6", -5, Map.of(), SessionProperties.defaults()).maxTurns()).isZero();

        StringWriter unlimitedOut = new StringWriter();
        createLoopService(unlimitedModel, "# Rules", unlimitedProps)
                .runTurn(new AgentSession("claude-sonnet-4-6", sandbox.root()),
                        "Read README many times", APPROVE_ALL, new PrintWriter(unlimitedOut, true));
        assertThat(unlimitedCalls.get()).isEqualTo(toolCallTurns + 1);
        assertThat(unlimitedOut.toString())
                .contains("Completed after 26 tool turns.")
                .doesNotContain("Reached maximum agent turn limit");

        AtomicInteger cappedCalls = new AtomicInteger(0);
        ChatModel infiniteToolModel = streamingModel(prompt ->
                toolCallFlux(null, toolCall("call_" + cappedCalls.getAndIncrement(), "readFile", "{\"path\":\"README.txt\"}")));
        TauProperties cappedProps = props("claude-sonnet-4-6", 2, Map.of(), SessionProperties.defaults());

        StringWriter cappedOut = new StringWriter();
        createLoopService(infiniteToolModel, "# Rules", cappedProps)
                .runTurn(new AgentSession("claude-sonnet-4-6", sandbox.root()),
                        "Loop forever", APPROVE_ALL, new PrintWriter(cappedOut, true));
        assertThat(cappedCalls.get()).isEqualTo(2);
        assertThat(cappedOut.toString()).contains("Reached maximum agent turn limit (2)");
    }

    @Test
    void routesToolLifecycleToCustomToolExecutionListenerWithoutInlineToolOutput() {
        AtomicInteger callIndex = new AtomicInteger(0);
        ChatModel stubModel = streamingModel(prompt -> switch (callIndex.getAndIncrement()) {
            case 0 -> toolCallFlux("Inspecting first.", toolCall("c1", "readFile", "{\"path\":\"README.txt\"}"));
            case 1 -> toolCallFlux(
                    null,
                    toolCall("c2", "writeFile", "{\"path\":\"ok.txt\",\"content\":\"yes\"}"),
                    toolCall("c3", "bash", "{\"command\":\"echo hi\"}"));
            default -> textFlux("All done.");
        });

        AgentLoopService loopService = createLoopService(stubModel, "# Rules");
        AgentSession session = new AgentSession("claude-sonnet-4-6", sandbox.root());
        session.setApprovalMode(AgentSession.ApprovalMode.ASK_ALWAYS);

        List<String> events = new ArrayList<>();
        ToolExecutionListener listener = new ToolExecutionListener() {
            @Override
            public void onAssistantTextStart() {
                events.add("text-start");
            }

            @Override
            public void onReadOnlyToolStart(String toolName, String summary, String formattedArgs) {
                events.add("ro-start:" + toolName + ":" + summary);
            }

            @Override
            public void onMutatingToolCall(String toolName, String formattedArgs) {
                events.add("mut-call:" + toolName);
            }

            @Override
            public void onToolApproval(String toolName, ApprovalStatus status) {
                events.add("approval:" + toolName + ":" + status);
            }

            @Override
            public void onToolExecuting(String toolName) {
                events.add("exec:" + toolName);
            }

            @Override
            public void onToolCompleted(String toolName, boolean readOnly, String resultSummary, boolean error) {
                events.add("done:" + toolName + ":" + error + ":" + resultSummary);
            }

            @Override
            public void onToolDeclined(String toolName) {
                events.add("declined:" + toolName);
            }

            @Override
            public void onTurnFinished() {
                events.add("turn-finished");
            }
        };

        StringWriter sw = new StringWriter();
        loopService.runTurn(
                session,
                "Inspect and update",
                (tool, args) -> "writeFile".equals(tool) ? ApprovalDecision.YES : ApprovalDecision.NO,
                new PrintWriter(sw, true),
                listener);

        assertThat(sw.toString())
                .contains("Inspecting first.")
                .contains("All done.")
                .doesNotContain("Reading README.txt")
                .doesNotContain("Tool call: writeFile")
                .doesNotContain("Executing writeFile")
                .doesNotContain("User declined bash");
        assertThat(events).containsExactly(
                "text-start",
                "ro-start:readFile:Reading README.txt...",
                "done:readFile:false:lines 1-1 of 1",
                "mut-call:writeFile",
                "approval:writeFile:USER_APPROVED",
                "exec:writeFile",
                "done:writeFile:false:wrote 3 bytes",
                "mut-call:bash",
                "approval:bash:USER_DECLINED",
                "declined:bash",
                "text-start",
                "turn-finished");
    }

    @Test
    void cancelsInFlightTurnCleanlyAndKeepsToolCallHistoryConsistent() {
        AtomicInteger callIndex = new AtomicInteger(0);
        AtomicBoolean cancelSignal = new AtomicBoolean(false);

        ChatModel stubModel = streamingModel(prompt -> {
            if (callIndex.getAndIncrement() == 0) {
                return toolCallFlux(
                        null,
                        toolCall("c1", "readFile", "{\"path\":\"README.txt\"}"),
                        toolCall("c2", "readFile", "{\"path\":\"README.txt\"}"));
            }
            return textFlux("Should not run.");
        });

        AgentLoopService loopService = createLoopService(stubModel, "# Rules");
        AgentSession session = new AgentSession("claude-sonnet-4-6", sandbox.root());

        List<String> executedTools = new ArrayList<>();
        ToolExecutionListener cancelAfterFirstTool = new ToolExecutionListener() {
            @Override
            public void onToolCompleted(String toolName, boolean readOnly, String resultSummary, boolean error) {
                executedTools.add(toolName);
                cancelSignal.set(true);
            }
        };

        AgentLoopService.TurnStatus status = loopService.runTurn(
                session, "Read twice", APPROVE_ALL, new PrintWriter(new StringWriter(), true),
                cancelAfterFirstTool, cancelSignal::get);

        assertThat(status).isEqualTo(AgentLoopService.TurnStatus.CANCELLED);
        assertThat(executedTools).hasSize(1);
        assertThat(callIndex.get()).isEqualTo(1);

        ToolResponseMessage toolMsg = sessionService.getActiveMessages(session.sessionId()).stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(toolMsg.getResponses()).hasSize(2);
        assertThat(toolMsg.getResponses().get(1).responseData()).contains("cancelled");
    }

    @Test
    void tracksSplitChunkUsageLiveAndIgnoresLeadingWhitespaceBeforeToolCalls() {
        AtomicInteger callIndex = new AtomicInteger(0);
        ChatModel stubModel = streamingModel(prompt -> {
            if (callIndex.getAndIncrement() == 0) {
                ChatResponseMetadata startMeta = ChatResponseMetadata.builder()
                        .usage(new DefaultUsage(12_000, 1, 12_001))
                        .build();
                ChatResponseMetadata endMeta = ChatResponseMetadata.builder()
                        .usage(new DefaultUsage(0, 500, 500))
                        .build();
                AssistantMessage toolCallMsg = AssistantMessage.builder()
                        .toolCalls(List.of(toolCall("c1", "readFile", "{\"path\":\"README.txt\"}")))
                        .build();
                return Flux.just(
                        new ChatResponse(List.of(new Generation(new AssistantMessage("\n"))), startMeta),
                        new ChatResponse(List.of(new Generation(toolCallMsg)), endMeta));
            }
            return Flux.just(usageResponse("\n\n  Done.\n", 14_000, 200, 14_200));
        });

        AgentLoopService loopService = createLoopService(stubModel, "# Rules");
        AgentSession session = new AgentSession("claude-sonnet-4-6", sandbox.root());

        AtomicInteger textStarts = new AtomicInteger(0);
        List<Long> observedTokensDuringTool = new ArrayList<>();
        ToolExecutionListener listener = new ToolExecutionListener() {
            @Override
            public void onAssistantTextStart() {
                textStarts.incrementAndGet();
            }

            @Override
            public void onReadOnlyToolStart(String toolName, String summary, String formattedArgs) {
                observedTokensDuringTool.add(loopService.estimateContextTokens(session));
            }
        };

        StringWriter output = new StringWriter();
        loopService.runTurn(session, "Check", APPROVE_ALL, new PrintWriter(output, true), listener);
        assertThat(output.toString()).isEqualTo("  Done.\n");

        assertThat(textStarts.get()).isEqualTo(1);
        assertThat(observedTokensDuringTool).containsExactly(12_500L);
        assertThat(loopService.estimateContextTokens(session)).isEqualTo(14_200L);
    }

    @Test
    void resumesFromDiskWithoutReplayingCompletedMutationsAndJournalsUsage() throws IOException {
        Path sessions = properties.sessions().resolvedSessionsPath();
        sessionService = fileSessionService(sessions);
        AgentSession session = new AgentSession("claude-sonnet-4-6", sandbox.root());
        AssistantMessage mutation = AssistantMessage.builder()
                .toolCalls(List.of(toolCall("write", "writeFile", "{\"path\":\"once.txt\",\"content\":\"written\"}")))
                .build();
        var start = ChatResponseMetadata.builder().usage(new DefaultUsage(20, 0, 20, null, 8L, 2L)).build();
        var end = ChatResponseMetadata.builder().usage(new DefaultUsage(0, 4, 4)).build();
        AgentLoopService first = createLoopService(streamingModel(prompt -> Flux.just(
                new ChatResponse(List.of(), start), new ChatResponse(List.of(new Generation(mutation)), end))), "# Rules");
        ToolExecutionListener interrupted = new ToolExecutionListener() {
            @Override
            public void onToolCompleted(String toolName, boolean readOnly, String summary, boolean error) {
                throw new IllegalStateException("simulated interruption after writing");
            }
        };
        StringWriter output = new StringWriter();
        var out = new PrintWriter(output, true);
        assertThatThrownBy(() -> first.runTurn(session, "Write once", APPROVE_ALL, out, interrupted))
                .isInstanceOf(IllegalStateException.class).hasMessage("simulated interruption after writing");
        Path written = tempDir.resolve("once.txt");
        assertThat(Files.readString(written)).isEqualTo("written");
        Files.writeString(written, "updated between processes");

        sessionService = fileSessionService(sessions);
        var reopened = new AgentSession(session.sessionId(), session.activeModel(), sandbox.root());
        AgentLoopService restarted = createLoopService(streamingModel(prompt -> {
            assertThat(prompt.getInstructions()).filteredOn(UserMessage.class::isInstance).hasSize(1);
            assertThat(((ToolResponseMessage) prompt.getInstructions().getLast()).getResponses().getFirst().responseData())
                    .contains("bytesWritten");
            return Flux.just(usageResponse("Resumed.", 30, 5, 35));
        }), "# Rules");
        restarted.runTurn(reopened, "/continue", (tool, args) -> {
            throw new AssertionError("Completed tool should never be approved or executed twice");
        }, out);
        assertThat(output.toString()).contains("Resumed.");
        assertThat(Files.readString(written)).isEqualTo("updated between processes");
        restarted.runTurn(reopened, "/continue", APPROVE_ALL, out);
        assertThat(output.toString()).contains("No interrupted turn is saved.");

        String journal = Files.readString(sessions.resolve("usage").resolve(session.sessionId() + ".jsonl"));
        assertThat(journal).doesNotContain("Write once", "once.txt", "Resumed.");
        var rows = journal.lines().filter(line -> !line.isBlank()).map(JSON_MAPPER::readTree).toList();
        assertThat(rows).hasSize(2);
        assertThat(rows.getFirst().path("inputTokens").asLong()).isEqualTo(20);
        assertThat(rows.getFirst().path("outputTokens").asLong()).isEqualTo(4);
        assertThat(rows.getFirst().path("cacheReadTokens").asLong()).isEqualTo(8);
        assertThat(rows.getFirst().path("cacheCreationTokens").asLong()).isEqualTo(2);
        assertThat(rows).extracting(row -> row.path("newTurn").asBoolean()).containsExactly(true, false);
    }

    private SessionService fileSessionService(Path sessions) {
        return DefaultSessionService.builder().sessionRepository(new FileSessionRepository(sessions, JSON_MAPPER)).build();
    }

    private AgentLoopService createLoopService(ChatModel chatModel, String agentsMarkdown) {
        return createLoopService(chatModel, agentsMarkdown, properties);
    }

    private AgentLoopService createLoopService(
            ChatModel chatModel, String agentsMarkdown, TauProperties tauProperties) {
        ChatClient chatClient = ChatClient.builder(chatModel)
                .defaultSystem("You are Tau.")
                .defaultAdvisors(AgentsMdSystemAdvisor.of(new AgentsMdDocument(agentsMarkdown)))
                .defaultAdvisors(AdvisorParams.toolCallingAdvisorAutoRegister(false))
                .defaultTools(codingTools)
                .build();
        return new AgentLoopService(ModelClientRegistry.forSingleClient(chatClient, tauProperties),
                sessionService, toolCallbacks, JSON_MAPPER, sandbox, tauProperties);
    }

    private AgentLoopService createCompactionLoopService(ChatModel chatModel, TauProperties tauProperties) {
        ChatClient chatClient = ChatClient.builder(chatModel)
                .defaultAdvisors(AdvisorParams.toolCallingAdvisorAutoRegister(false))
                .build();
        return new AgentLoopService(
                ModelClientRegistry.forSingleClient(chatClient, chatModel, tauProperties),
                sessionService, toolCallbacks, JSON_MAPPER, sandbox, tauProperties);
    }

    private TauProperties props(
            String model, int maxTurns, Map<String, ModelConfig> models, SessionProperties sessions) {
        return new TauProperties(
                model, tempDir.toString(), maxTurns, 10, 10_000, 500, 100, models, List.of(),
                new SessionProperties(tempDir.resolve("sessions").toString(), sessions.compaction()));
    }

    private static ModelConfig modelWithWindow(String modelId, int contextWindow) {
        return new ModelConfig(
                ModelConfig.Provider.ANTHROPIC, modelId, null, null, null, null, null, Map.of(), null, contextWindow);
    }

    private static ToolCall toolCall(String id, String name, String args) {
        return new ToolCall(id, "function", name, args);
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse usageResponse(String text, int prompt, int completion, int total) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(prompt, completion, total))
                .build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))), metadata);
    }

    private static Flux<ChatResponse> textFlux(String text) {
        return Flux.just(textResponse(text));
    }

    private static Flux<ChatResponse> toolCallFlux(String content, ToolCall... calls) {
        AssistantMessage.Builder builder = AssistantMessage.builder().toolCalls(List.of(calls));
        if (content != null) {
            builder.content(content);
        }
        return Flux.just(new ChatResponse(List.of(new Generation(builder.build()))));
    }

    private static ChatModel streamingModel(Function<Prompt, Flux<ChatResponse>> handler) {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return stream(prompt).blockLast();
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return handler.apply(prompt);
            }
        };
    }
}
