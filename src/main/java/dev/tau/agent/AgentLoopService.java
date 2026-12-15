package dev.tau.agent;

import dev.tau.cli.AnsiStyle;
import dev.tau.config.ModelClientRegistry;
import dev.tau.config.ModelConfig;
import dev.tau.config.SessionProperties.CompactionProperties;
import dev.tau.config.TauProperties;
import dev.tau.session.FileSessionRepository;
import dev.tau.tools.BashOutputSink;
import dev.tau.tools.CodingTools;
import dev.tau.tools.WorkspaceSandbox;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.agent.RunException;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.checkpoint.CheckpointFeature;
import org.springframework.ai.agent.checkpoint.CheckpointStore;
import org.springframework.ai.agent.checkpoint.FileCheckpointStore;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.GraphWalker;
import org.springframework.ai.autoconfigure.agents.advisor.AgentsMdAdvisorParams;
import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.ChatModelSummarizer;
import org.springframework.ai.session.compaction.CompactionRequest;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.ai.session.compaction.CompactionStrategy;
import org.springframework.ai.session.compaction.CompactionTrigger;
import org.springframework.ai.session.compaction.CompositeCompactionTrigger;
import org.springframework.ai.session.compaction.SummaryRequest;
import org.springframework.ai.session.compaction.TokenCountTrigger;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checkpointed Spring AI Agent graph with Spring AI 2.1 {@link SessionService} memory
 * and synchronous human-in-the-loop approval for mutating/execution tools.
 */
@Service
public class AgentLoopService {

    public enum TurnStatus {
        COMPLETED,
        CANCELLED
    }

    private static final Logger logger = LoggerFactory.getLogger(AgentLoopService.class);

    private final ModelClientRegistry modelClientRegistry;
    private final SessionService sessionService;
    private final Map<String, ToolCallback> toolCallbackByName;
    private final JsonMapper jsonMapper;
    private final WorkspaceSandbox sandbox;
    private final TauProperties properties;
    private final BashOutputSink bashOutputSink;
    private final Path checkpointDirectory;
    private final TokenMetrics tokenMetrics;

    public AgentLoopService(
            ModelClientRegistry modelClientRegistry,
            SessionService sessionService,
            List<ToolCallback> codingToolCallbacks,
            JsonMapper jsonMapper,
            WorkspaceSandbox sandbox,
            TauProperties properties) {
        this(modelClientRegistry, sessionService, codingToolCallbacks, jsonMapper, sandbox, properties,
                new BashOutputSink());
    }

    @Autowired
    public AgentLoopService(
            ModelClientRegistry modelClientRegistry,
            SessionService sessionService,
            List<ToolCallback> codingToolCallbacks,
            JsonMapper jsonMapper,
            WorkspaceSandbox sandbox,
            TauProperties properties,
            BashOutputSink bashOutputSink) {
        Path sessionDirectory = properties.sessions().resolvedSessionsPath();
        this.checkpointDirectory = sessionDirectory.resolve("checkpoints");
        this.tokenMetrics = new TokenMetrics(jsonMapper, sessionDirectory.resolve("usage"));
        this.modelClientRegistry = modelClientRegistry;
        this.sessionService = sessionService;
        this.jsonMapper = jsonMapper;
        this.sandbox = sandbox;
        this.properties = properties;
        this.bashOutputSink = bashOutputSink != null ? bashOutputSink : new BashOutputSink();

        Map<String, ToolCallback> map = new LinkedHashMap<>();
        for (ToolCallback callback : codingToolCallbacks) {
            map.put(callback.getToolDefinition().name(), callback);
        }
        this.toolCallbackByName = Map.copyOf(map);
    }

    /**
     * Resets the given session in Spring AI's {@link SessionService} and returns a brand-new session.
     */
    public AgentSession resetSession(AgentSession currentSession) {
        if (currentSession != null) {
            withSessionLock(runId(currentSession), () -> {
                checkpointStore().delete(runId(currentSession));
                sessionService.delete(currentSession.sessionId());
                return null;
            });
            return new AgentSession(currentSession.activeModel(), sandbox.root());
        }
        return new AgentSession(properties.model(), sandbox.root());
    }

    /**
     * Runs a complete multi-turn agentic loop for a single user prompt until the assistant
     * produces a final response with no pending tool calls (or max turns is reached).
     */
    public void runTurn(
            AgentSession session,
            String userInput,
            ToolApprovalHandler approvalHandler,
            PrintWriter out) {
        runTurn(session, userInput, approvalHandler, out, ToolExecutionListener.inline(out));
    }

    /**
     * Runs a complete multi-turn agentic loop for a single user prompt, routing tool lifecycle
     * events through the supplied {@link ToolExecutionListener}.
     */
    public void runTurn(
            AgentSession session,
            String userInput,
            ToolApprovalHandler approvalHandler,
            PrintWriter out,
            ToolExecutionListener toolListener) {
        runTurn(session, userInput, approvalHandler, out, toolListener, () -> false);
    }

    /**
     * Runs a complete multi-turn agentic loop for a single user prompt, routing tool lifecycle
     * events through {@code toolListener} and honoring {@code cancelSignal} to abort mid-stream
     * or between tool calls while keeping session history consistent.
     */
    public TurnStatus runTurn(
            AgentSession session,
            String userInput,
            ToolApprovalHandler approvalHandler,
            PrintWriter out,
            ToolExecutionListener toolListener,
            BooleanSupplier cancelSignal) {

        ToolExecutionListener listener = toolListener != null ? toolListener : ToolExecutionListener.inline(out);
        RunIdentification runId = runId(session);
        return withSessionLock(runId,
                () -> executeTurn(session, userInput, approvalHandler, out, listener, cancelSignal, runId));
    }

    private TurnStatus executeTurn(AgentSession session, String input, ToolApprovalHandler approval,
            PrintWriter out, ToolExecutionListener listener, BooleanSupplier cancelled, RunIdentification runId) {
        boolean resume = "/continue".equalsIgnoreCase(input);
        CheckpointStore checkpoints = checkpointStore();
        boolean pending = checkpoints.getLatestSnapshot(runId) != null;
        if (pending != resume) {
            out.println(AnsiStyle.yellow(pending ? "An interrupted turn is saved. Use /continue to resume it."
                    : "No interrupted turn is saved."));
            out.flush();
            return TurnStatus.COMPLETED;
        }

        ensureSessionExists(session);
        session.setCachedEstimatedContextTokens(computeEstimatedTokensFromSession(session));
        var start = Node.builder("record-input").inputType(TurnStep.class).outputType(TurnStep.class)
                .action(step -> step).build();
        var model = Node.builder("model").inputType(TurnStep.class).outputType(TurnStep.class)
                .action(step -> modelStep(session, step, out, listener, cancelled)).build();
        var tools = Node.builder("tools").inputType(TurnStep.class).outputType(TurnStep.class)
                .action(step -> toolStep(session, step, approval, out, listener, cancelled)).build();
        var graph = Graph.builder().inputType(TurnStep.class).outputType(TurnStep.class).build(edges -> {
            edges.edge(edges.start, start);
            edges.edge(start, model);
            edges.conditionalEdge(model, tools, TurnStep::needsTools);
            edges.edge(model, edges.end);
            edges.conditionalEdge(tools, model, TurnStep::needsTools);
            edges.edge(tools, edges.end);
        });
        var agent = GraphAgent.builder(graph)
                .attribute(GraphWalker.MAX_ITERATIONS, context -> Integer.MAX_VALUE)
                .enable(new CheckpointFeature(checkpoints))
                .build();
        try {
            var result = resume ? agent.resumeResult(runId, Boolean.TRUE)
                    : agent.result(new TurnStep(UUID.randomUUID().toString(), input,
                            session.activeModel(), sandbox.root().toString(),
                        session.activeTargetPath() == null ? sandbox.root().toString() : session.activeTargetPath().toString(),
                        !session.isAutoApprove(),
                        1, true, false), runId);
            return result.output().cancelled() ? TurnStatus.CANCELLED : TurnStatus.COMPLETED;
        } catch (RunException ex) {
            if (ex.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw ex;
        } finally {
            session.clearCachedEstimatedContextTokens();
            listener.onTurnFinished();
        }
    }

    private CheckpointStore checkpointStore() {
        return new FileCheckpointStore(checkpointDirectory.toFile());
    }

    private static RunIdentification runId(AgentSession session) {
        return new RunIdentification(session.sessionId(), "tau-turn");
    }

    private <T> T withSessionLock(RunIdentification runId, Supplier<T> action) {
        if (!FileSessionRepository.isValidSessionId(runId.sessionId())) {
            throw new IllegalArgumentException("Invalid session ID");
        }
        var lockPath = checkpointDirectory.resolve(runId.sessionId() + ".lock");
        try {
            Files.createDirectories(checkpointDirectory);
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not create checkpoint directory", ex);
        }
        try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var lock = channel.tryLock()) {
            if (lock != null) {
                return action.get();
            }
        } catch (OverlappingFileLockException ex) {
            throw new IllegalStateException("Session is active in another turn.", ex);
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not lock session", ex);
        }
        throw new IllegalStateException("Session is active in another turn.");
    }

    public record TurnStep(String id, String prompt, String model, String workspace, String target,
            boolean requireApproval, int number, boolean needsTools, boolean cancelled) {
        TurnStep finish(boolean cancelled) {
            return new TurnStep(id, prompt, model, workspace, target, requireApproval, number, false, cancelled);
        }

        String eventId(String event) {
            return id + ":" + number + ":" + event;
        }
    }

    private TurnStep modelStep(AgentSession session, TurnStep step, PrintWriter out,
            ToolExecutionListener listener, BooleanSupplier cancelled) {
        restoreTarget(session, step);
        if (isCancelled(cancelled)) {
            return step.finish(true);
        }
        if (step.number() == 1 && findEvent(session, step.eventId("user")) == null) {
            UserMessage user = new UserMessage(step.prompt());
            appendMessage(session, step.eventId("user"), user);
            session.addEstimatedContextTokens(estimateMessageTokens(user));
        }

        SessionEvent saved = findEvent(session, step.eventId("assistant"));
        AssistantMessage message;
        if (saved != null) {
            message = (AssistantMessage) saved.getMessage();
        } else {
            var resolved = modelClientRegistry.resolve(step.model());
            ChatOptions.Builder options = resolved.descriptor().provider() == ModelConfig.Provider.OPENAI
                    ? OpenAiChatOptions.builder().model(resolved.modelId()).streamUsage(true)
                    : ToolCallingChatOptions.builder().model(resolved.modelId());
            var request = resolved.chatClient().prompt()
                    .messages(sessionService.getActiveMessages(session.sessionId()))
                    .options(options)
                    .advisors(AdvisorParams.toolCallingAdvisorAutoRegister(false));
            if (session.activeTargetPath() != null) {
                request = request.advisors(AgentsMdAdvisorParams.target(session.activeTargetPath()));
            }

            var response = new AtomicReference<ChatResponse>();
            var streamed = new AtomicBoolean();
            var newline = new AtomicBoolean();
            var usage = new UsageTracker(resolved.descriptor().provider() == ModelConfig.Provider.ANTHROPIC);
            var stream = new MessageAggregator().aggregate(request.stream().chatResponse(), response::set);
            boolean stopped = consumeStreamWithCancellation(stream, session, out, streamed, newline,
                    new StringBuilder(), usage, listener, cancelled);
            if (streamed.get() && !newline.get()) {
                out.println();
                out.flush();
            }
            if (stopped || isCancelled(cancelled)) {
                return step.finish(true);
            }
            ChatResponse completed = response.get();
            if (completed == null || completed.getResult() == null) {
                listener.onAssistantTextStart();
                out.println(AnsiStyle.yellow("No response received from model."));
                out.flush();
                return step.finish(false);
            }

            usage.record(completed, session);
            if (usage.effectiveTokens() == 0) {
                session.clearReportedContextTokens();
            }
            message = completed.getResult().getOutput();
            tokenMetrics.record(session.sessionId(), resolved, completed, usage.snapshot(), "chat", step.number() == 1);
            appendMessage(session, step.eventId("assistant"), message);
            session.addCachedEstimatedContextTokens(estimateMessageTokens(message));
        }

        if (!message.hasToolCalls()) {
            compactIfNeeded(session, out, listener);
            return step.finish(false);
        }
        return step;
    }

    private TurnStep toolStep(AgentSession session, TurnStep step, ToolApprovalHandler approval,
            PrintWriter out, ToolExecutionListener listener, BooleanSupplier cancelled) {
        restoreTarget(session, step);
        AssistantMessage assistant = (AssistantMessage) findEvent(session, step.eventId("assistant")).getMessage();
        if (findEvent(session, step.eventId("tools")) == null) {
            var responses = handleToolCalls(session, step, assistant.getToolCalls(), approval, listener, cancelled);
            var message = ToolResponseMessage.builder().responses(responses).build();
            appendMessage(session, step.eventId("tools"), message);
            session.addEstimatedContextTokens(estimateMessageTokens(message));
        } else {
            assistant.getToolCalls().forEach(call -> updateActiveTargetPathFromArgs(session, call.arguments()));
        }
        if (isCancelled(cancelled)) {
            return step.finish(true);
        }
        compactIfNeeded(session, out, listener);
        if (properties.maxTurns() > 0 && step.number() >= properties.maxTurns()) {
            listener.onAssistantTextStart();
            out.println(AnsiStyle.yellow("Reached maximum agent turn limit (%d). Send another message to continue."
                    .formatted(properties.maxTurns())));
            out.flush();
            return step.finish(false);
        }
        return new TurnStep(step.id(), step.prompt(), step.model(), step.workspace(),
                session.activeTargetPath().toString(), !session.isAutoApprove(), step.number() + 1, true, false);
    }

    private void restoreTarget(AgentSession session, TurnStep step) {
        if (!sandbox.root().toString().equals(step.workspace())) {
            throw new IllegalStateException("Continue the interrupted turn from its original workspace: " + step.workspace());
        }
        session.setActiveTargetPath(sandbox.root());
        try {
            session.setActiveTargetPath(sandbox.resolveSafe(step.target(), true));
        } catch (SecurityException ex) {
            logger.debug("Saved AGENTS.md target is no longer accessible", ex);
        }
        if (step.requireApproval() && session.isAutoApprove()) {
            session.setApprovalMode(AgentSession.ApprovalMode.ASK_ALWAYS);
        }
    }

    private SessionEvent findEvent(AgentSession session, String id) {
        return sessionService.getEvents(session.sessionId()).reversed().stream()
                .filter(event -> id.equals(event.getId()))
                .findFirst().orElse(null);
    }

    private void appendMessage(AgentSession session, String id, Message message) {
        sessionService.appendEvent(SessionEvent.builder().sessionId(session.sessionId()).id(id)
                .type(EventType.MESSAGE).message(message).build());
    }

    private boolean consumeStreamWithCancellation(
            Flux<ChatResponse> stream,
            AgentSession session,
            PrintWriter out,
            AtomicBoolean streamedAnyText,
            AtomicBoolean endedWithNewline,
            StringBuilder leadingWhitespace,
            UsageTracker usageTracker,
            ToolExecutionListener listener,
            BooleanSupplier cancelSignal) {
        var cancellation = Flux.interval(Duration.ofMillis(40))
                .filter(tick -> isCancelled(cancelSignal)).next();
        try {
            stream.takeUntilOther(cancellation)
                    .takeWhile(chunk -> !isCancelled(cancelSignal))
                    .doOnNext(chunk -> {
                        usageTracker.record(chunk, session);
                        streamTextChunk(chunk, out, streamedAnyText, endedWithNewline, leadingWhitespace, listener);
                    })
                    .blockLast();
        } catch (RuntimeException ex) {
            if (!isCancelled(cancelSignal)) {
                throw ex;
            }
        }
        return isCancelled(cancelSignal);
    }

    private static boolean isCancelled(BooleanSupplier cancelSignal) {
        return cancelSignal != null && cancelSignal.getAsBoolean();
    }

    /**
     * Immediately attempts to compact the session's active history using Spring AI 2.1's
     * {@link WindowCompactionStrategy} backed by {@link ChatModelSummarizer}.
     *
     * @param session the active session
     * @param keepLastTurnsOverride optional positive override for how many recent turns to keep verbatim
     * @return the resulting {@link CompactionResult} (or {@link CompactionResult#unchanged()} if no compaction occurred)
     */
    public CompactionResult compactSession(AgentSession session, Integer keepLastTurnsOverride) {
        if (session == null) {
            return CompactionResult.unchanged();
        }
        return withSessionLock(runId(session), () -> compactSavedSession(session, keepLastTurnsOverride));
    }

    private CompactionResult compactSavedSession(AgentSession session, Integer keepLastTurnsOverride) {
        if (checkpointStore().getLatestSnapshot(runId(session)) != null) {
            throw new IllegalStateException("Use /continue to finish the interrupted turn before compacting.");
        }
        if (sessionService.findById(session.sessionId()) == null) {
            return CompactionResult.unchanged();
        }
        CompactionProperties compaction = properties.sessions().compaction();
        int keepTurns = (keepLastTurnsOverride != null && keepLastTurnsOverride > 0)
                ? keepLastTurnsOverride
                : compaction.keepLastTurns();
        CompactionStrategy strategy = buildCompactionStrategy(session, keepTurns);
        if (strategy == null) {
            return CompactionResult.unchanged();
        }
        CompactionResult result = sessionService.compact(session.sessionId(), request -> true, strategy);
        if (!result.isUnchanged()) {
            session.clearReportedContextTokens();
            session.clearCachedEstimatedContextTokens();
        }
        return result;
    }

    /**
     * Returns the current context size in tokens for the given session, preferring the most recent
     * provider-reported usage and falling back to an in-memory / character-based estimate over active messages.
     */
    public long estimateContextTokens(AgentSession session) {
        if (session == null) {
            return 0L;
        }
        long reported = session.lastReportedContextTokens();
        if (reported >= 0) {
            return reported;
        }
        long cached = session.cachedEstimatedContextTokens();
        if (cached >= 0) {
            return cached;
        }
        return computeEstimatedTokensFromSession(session);
    }

    private long computeEstimatedTokensFromSession(AgentSession session) {
        if (session == null || sessionService.findById(session.sessionId()) == null) {
            return 0L;
        }
        List<Message> activeMessages = sessionService.getActiveMessages(session.sessionId());
        long totalChars = 0L;
        for (Message message : activeMessages) {
            totalChars += estimateMessageChars(message);
        }
        return totalChars == 0L ? 0L : (totalChars + 3L) / 4L;
    }

    private static long estimateMessageTokens(Message message) {
        long chars = estimateMessageChars(message);
        return chars == 0L ? 0L : (chars + 3L) / 4L;
    }

    private static long estimateMessageChars(Message message) {
        if (message == null) {
            return 0L;
        }
        long totalChars = 0L;
        String text = message.getText();
        if (text != null) {
            totalChars += text.length();
        }
        if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
            for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                if (call.name() != null) {
                    totalChars += call.name().length();
                }
                if (call.arguments() != null) {
                    totalChars += call.arguments().length();
                }
            }
        } else if (message instanceof ToolResponseMessage toolResponse) {
            for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
                if (response.name() != null) {
                    totalChars += response.name().length();
                }
                if (response.responseData() != null) {
                    totalChars += response.responseData().length();
                }
            }
        }
        return totalChars;
    }

    private static final class UsageTracker {
        private final boolean cacheOutsidePrompt;
        private int prompt;
        private int completion;
        private int total;
        private long cacheRead;
        private long cacheWrite;

        UsageTracker(boolean cacheOutsidePrompt) {
            this.cacheOutsidePrompt = cacheOutsidePrompt;
        }

        synchronized void record(ChatResponse response, AgentSession session) {
            if (response == null || response.getMetadata() == null) {
                return;
            }
            Usage usage = response.getMetadata().getUsage();
            if (usage == null) {
                return;
            }
            prompt = Math.max(prompt, (int) TokenMetrics.tokens(usage.getPromptTokens()));
            completion = Math.max(completion, (int) TokenMetrics.tokens(usage.getCompletionTokens()));
            total = Math.max(total, (int) TokenMetrics.tokens(usage.getTotalTokens()));
            cacheRead = Math.max(cacheRead, TokenMetrics.tokens(usage.getCacheReadInputTokens()));
            cacheWrite = Math.max(cacheWrite, TokenMetrics.tokens(usage.getCacheWriteInputTokens()));
            if (effectiveTokens() > 0) {
                session.setLastReportedContextTokens(effectiveTokens());
            }
        }

        synchronized Usage snapshot() {
            return new DefaultUsage(prompt, completion, total, null, cacheRead, cacheWrite);
        }

        synchronized long effectiveTokens() {
            long extraCacheTokens = cacheOutsidePrompt ? cacheRead + cacheWrite : 0;
            return Math.max(total, (long) prompt + completion + extraCacheTokens);
        }
    }

    private void compactIfNeeded(AgentSession session, PrintWriter out, ToolExecutionListener listener) {
        CompactionProperties compaction = properties.sessions().compaction();
        if (!compaction.isEnabled()) {
            return;
        }
        CompactionTrigger trigger = buildCompactionTrigger(session, compaction);
        if (trigger == null) {
            return;
        }
        CompactionStrategy strategy = buildCompactionStrategy(session, compaction.keepLastTurns());
        if (strategy == null) {
            return;
        }
        try {
            CompactionResult result = sessionService.compact(session.sessionId(), trigger, strategy);
            boolean atThreshold = isContextAtOrAboveThreshold(session, compaction.contextThresholdPercent());
            if (result.isUnchanged() && compaction.keepLastTurns() > 1 && atThreshold) {
                CompactionStrategy tightStrategy = buildCompactionStrategy(session, 1);
                if (tightStrategy != null) {
                    result = sessionService.compact(session.sessionId(), trigger, tightStrategy);
                }
            }
            if (result.isUnchanged() && atThreshold) {
                CompactionStrategy intraTurnStrategy = buildIntraTurnCompactionStrategy(session);
                if (intraTurnStrategy != null) {
                    result = sessionService.compact(session.sessionId(), trigger, intraTurnStrategy);
                }
            }
            if (!result.isUnchanged()) {
                session.clearReportedContextTokens();
                session.setCachedEstimatedContextTokens(computeEstimatedTokensFromSession(session));
                String savings = result.tokensEstimatedSaved() > 0
                        ? ", ~" + result.tokensEstimatedSaved() + " tokens saved"
                        : "";
                listener.onAssistantTextStart();
                out.println(AnsiStyle.dim(
                        "  (compacted " + result.coveredEventCount() + " events into rolling summary" + savings + ")"));
                out.flush();
            }
        } catch (Exception ex) {
            logger.debug("Session compaction failed for '{}'; continuing with uncompacted view", session.sessionId(), ex);
            listener.onAssistantTextStart();
            String reason = ex.getMessage() != null && !ex.getMessage().isBlank()
                    ? ex.getMessage()
                    : ex.getClass().getSimpleName();
            out.println(AnsiStyle.dim("  (session compaction skipped: " + truncateSingleLine(reason, 160) + ")"));
            out.flush();
        }
    }

    private CompactionTrigger buildCompactionTrigger(AgentSession session, CompactionProperties compaction) {
        List<CompactionTrigger> triggers = new ArrayList<>();
        if (compaction.contextThresholdPercent() > 0) {
            int thresholdPercent = compaction.contextThresholdPercent();
            triggers.add(request -> isContextAtOrAboveThreshold(session, thresholdPercent));
        }
        if (compaction.maxTurns() > 0) {
            triggers.add(new TurnCountTrigger(compaction.maxTurns()));
        }
        if (compaction.maxTokens() > 0) {
            triggers.add(TokenCountTrigger.builder()
                    .threshold(compaction.maxTokens())
                    .build());
        }
        if (triggers.isEmpty()) {
            return null;
        }
        if (triggers.size() == 1) {
            return triggers.getFirst();
        }
        return CompositeCompactionTrigger.anyOf(triggers.toArray(CompactionTrigger[]::new));
    }

    boolean isContextAtOrAboveThreshold(AgentSession session, int thresholdPercent) {
        if (session == null || thresholdPercent <= 0) {
            return false;
        }
        int contextWindow = modelClientRegistry.describe(session.activeModel()).contextWindow();
        if (contextWindow <= 0) {
            return false;
        }
        long usedTokens = estimateContextTokens(session);
        long thresholdTokens = Math.max(1L, Math.round(contextWindow * (thresholdPercent / 100.0)));
        return usedTokens >= thresholdTokens;
    }

    private CompactionStrategy buildCompactionStrategy(AgentSession session, int keepLastTurns) {
        ChatModelSummarizer summarizer = buildSummarizer(session);
        if (summarizer == null) {
            return null;
        }
        return WindowCompactionStrategy.builder()
                .lastTurns(keepLastTurns)
                .summarizer(summarizer)
                .build();
    }

    /**
     * Fallback compaction strategy for a single long user turn containing many tool calls/responses.
     * Summarizes earlier tool exchanges with {@link ChatModelSummarizer} while preserving the original
     * user prompt intent and the latest complete tool call + response pair verbatim.
     */
    private CompactionStrategy buildIntraTurnCompactionStrategy(AgentSession session) {
        ChatModelSummarizer summarizer = buildSummarizer(session);
        if (summarizer == null) {
            return null;
        }
        return (CompactionRequest request) -> compactWithinSingleTurn(request, summarizer);
    }

    private CompactionResult compactWithinSingleTurn(CompactionRequest request, ChatModelSummarizer summarizer) {
        List<SessionEvent> events = request.events();
        if (events == null || events.size() < 4) {
            return CompactionResult.unchanged();
        }
        List<SessionEvent> pinned = new ArrayList<>();
        List<SessionEvent> nonSystem = new ArrayList<>();
        for (SessionEvent event : events) {
            if (event.getMessage() instanceof org.springframework.ai.chat.messages.SystemMessage) {
                pinned.add(event);
            } else {
                nonSystem.add(event);
            }
        }
        // Keep the latest AssistantMessage(toolCalls) + ToolResponseMessage pair intact when present.
        int keepTail = 0;
        int n = nonSystem.size();
        if (n >= 4
                && nonSystem.get(n - 1).getMessage() instanceof ToolResponseMessage
                && nonSystem.get(n - 2).getMessage() instanceof AssistantMessage assistant
                && assistant.hasToolCalls()) {
            keepTail = 2;
        } else if (n < 3) {
            return CompactionResult.unchanged();
        }

        int splitIdx = n - keepTail;
        if (splitIdx < 2) {
            return CompactionResult.unchanged();
        }

        List<SessionEvent> toSummarize = nonSystem.subList(0, splitIdx);
        List<SessionEvent> preserved = keepTail > 0 ? List.copyOf(nonSystem.subList(splitIdx, n)) : List.of();

        String originalUserPrompt = toSummarize.stream()
                .map(SessionEvent::getMessage)
                .filter(UserMessage.class::isInstance)
                .map(Message::getText)
                .filter(t -> t != null && !t.isBlank())
                .reduce((first, second) -> second)
                .orElse("");

        List<Message> summaryMessages = summarizer.summarize(
                new SummaryRequest(request.session(), List.of(), List.copyOf(toSummarize), preserved));
        if (summaryMessages == null || summaryMessages.isEmpty()) {
            return CompactionResult.unchanged();
        }

        List<Message> finalSummary = new ArrayList<>(summaryMessages);
        // Ensure valid User -> Assistant(toolCalls) alternation before preserved tool exchange.
        if (keepTail > 0 && !(finalSummary.getLast() instanceof UserMessage)) {
            String continuation = originalUserPrompt.isBlank()
                    ? "Continue executing the task based on the rolling summary above and the latest tool result below."
                    : "Continue executing the original user request ("
                            + truncateSingleLine(originalUserPrompt, 400)
                            + ") based on the summary above and the latest tool result below.";
            finalSummary.add(new UserMessage(continuation));
        }

        long beforeTokens = toSummarize.stream()
                .map(SessionEvent::getMessage)
                .mapToLong(AgentLoopService::estimateMessageTokens)
                .sum();
        long afterTokens = finalSummary.stream()
                .mapToLong(AgentLoopService::estimateMessageTokens)
                .sum();
        int saved = (int) Math.max(0L, beforeTokens - afterTokens);

        return new CompactionResult(
                List.copyOf(toSummarize),
                List.copyOf(pinned),
                preserved,
                List.copyOf(finalSummary),
                saved,
                "intra-turn-window");
    }

    private ChatModelSummarizer buildSummarizer(AgentSession session) {
        CompactionProperties compaction = properties.sessions().compaction();
        String summarizerModelName = compaction.hasCustomModel()
                ? compaction.model()
                : session.activeModel();
        ModelClientRegistry.ResolvedModel resolved = modelClientRegistry.resolve(summarizerModelName);
        if (resolved.chatModel() == null) {
            logger.debug("No ChatModel available for summarizer model '{}'; skipping compaction", summarizerModelName);
            return null;
        }
        ChatOptions summaryOptions = buildSummaryOptions(resolved);
        ChatModel summarizerModel = prompt -> {
            ChatResponse response = resolved.chatModel().call(prompt);
            tokenMetrics.record(session.sessionId(), resolved, response, response.getMetadata().getUsage(), "compaction", false);
            return response;
        };
        return ChatModelSummarizer.builder(summarizerModel)
                .chatOptions(summaryOptions)
                .overlapSize(compaction.overlapSize())
                .build();
    }

    /**
     * Builds provider-compatible {@link ChatOptions} for compaction summarization by mutating
     * the underlying {@link ChatModel}'s default options when available (preserving concrete
     * provider types like {@link OpenAiChatOptions} or {@code AnthropicChatOptions}, timeouts,
     * and token limits without setting unsupported sampling parameters).
     */
    static ChatOptions buildSummaryOptions(ModelClientRegistry.ResolvedModel resolved) {
        ChatOptions defaultOptions = resolved.chatModel().getOptions();
        if (defaultOptions != null) {
            return defaultOptions.mutate()
                    .model(resolved.modelId())
                    .build();
        }
        if (resolved.descriptor().provider() == ModelConfig.Provider.OPENAI) {
            return OpenAiChatOptions.builder()
                    .model(resolved.modelId())
                    .build();
        }
        // Only set model on ChatOptions; never set temperature, topP, or topK (Anthropic rejects them).
        return ChatOptions.builder()
                .model(resolved.modelId())
                .build();
    }

    private void ensureSessionExists(AgentSession session) {
        sessionService.findOrCreate(CreateSessionRequest.builder()
                .id(session.sessionId())
                .metadata("workspace", sandbox.root().toString())
                .metadata("model", session.activeModel())
                .build());
    }

    private void streamTextChunk(
            ChatResponse chunk,
            PrintWriter out,
            AtomicBoolean streamedAnyText,
            AtomicBoolean endedWithNewline,
            StringBuilder leadingWhitespace,
            ToolExecutionListener toolListener) {
        if (chunk == null) {
            return;
        }
        Generation generation = chunk.getResult();
        if (generation == null || generation.getOutput() == null) {
            return;
        }
        String text = generation.getOutput().getText();
        if (text == null || text.isEmpty()) {
            return;
        }
        String toPrint = text;
        if (!streamedAnyText.get()) {
            if (text.isBlank()) {
                leadingWhitespace.append(text);
                return;
            }
            streamedAnyText.set(true);
            toolListener.onAssistantTextStart();
            if (!leadingWhitespace.isEmpty()) {
                toPrint = stripLeadingBlankLines(leadingWhitespace.append(text).toString());
                leadingWhitespace.setLength(0);
            } else {
                toPrint = stripLeadingBlankLines(text);
            }
        }
        if (!toPrint.isEmpty()) {
            endedWithNewline.set(toPrint.charAt(toPrint.length() - 1) == '\n');
            out.print(toPrint);
            out.flush();
        }
    }

    private static String stripLeadingBlankLines(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int len = text.length();
        int firstNonWs = 0;
        while (firstNonWs < len && Character.isWhitespace(text.charAt(firstNonWs))) {
            firstNonWs++;
        }
        int lastNewline = -1;
        for (int i = 0; i < firstNonWs; i++) {
            if (text.charAt(i) == '\n' || text.charAt(i) == '\r') {
                lastNewline = i;
            }
        }
        return lastNewline >= 0 ? text.substring(lastNewline + 1) : text;
    }

    private List<ToolResponseMessage.ToolResponse> handleToolCalls(
            AgentSession session,
            TurnStep step,
            List<AssistantMessage.ToolCall> toolCalls,
            ToolApprovalHandler approvalHandler,
            ToolExecutionListener toolListener,
            BooleanSupplier cancelSignal) {

        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>(toolCalls.size());
        for (AssistantMessage.ToolCall toolCall : toolCalls) {
            String toolName = toolCall.name();
            if (isCancelled(cancelSignal)) {
                responses.add(new ToolResponseMessage.ToolResponse(
                        toolCall.id(), toolName, buildCancelledResponse(toolName)));
                continue;
            }
            String rawArgs = toolCall.arguments() == null ? "{}" : toolCall.arguments();
            String formattedArgs = formatJson(rawArgs);
            updateActiveTargetPathFromArgs(session, rawArgs);

            boolean readOnly = CodingTools.isReadOnly(toolName);
            String callId = step.eventId("tool-" + responses.size());
            String result;
            if (readOnly) {
                toolListener.onReadOnlyToolStart(toolName, buildReadOnlySummary(toolName, rawArgs), formattedArgs);
                result = executeToolStreaming(toolName, rawArgs, toolListener);
            } else {
                result = runMutatingTool(session, toolName, rawArgs, formattedArgs, callId,
                        approvalHandler, toolListener, cancelSignal);
            }
            if (result != null) {
                ToolResultSummary summary = summarizeToolResult(toolName, result);
                toolListener.onToolCompleted(toolName, readOnly, summary.text(), summary.error());
            } else {
                result = isCancelled(cancelSignal) ? buildCancelledResponse(toolName) : buildDeclinedResponse(toolName);
            }
            responses.add(new ToolResponseMessage.ToolResponse(toolCall.id(), toolName, result));
        }
        return responses;
    }

    private String runMutatingTool(AgentSession session, String name, String arguments, String formattedArguments,
            String callId, ToolApprovalHandler approval, ToolExecutionListener listener, BooleanSupplier cancelled) {
        SessionEvent completed = findEvent(session, callId + "-completed");
        if (completed != null) {
            return (String) completed.getPayload().get("result");
        }
        if (findEvent(session, callId + "-started") != null) {
            return toErrorJson("Execution was interrupted and its outcome is unknown. Check the workspace before retrying.");
        }

        listener.onMutatingToolCall(name, formattedArguments);
        boolean approved = checkApproval(session, name, approvalArgumentsWithPreview(name, arguments, formattedArguments),
                approval, listener);
        if (isCancelled(cancelled)) {
            return null;
        }
        if (!approved) {
            listener.onToolDeclined(name);
            return null;
        }
        listener.onToolExecuting(name);
        sessionService.appendEvent(SessionEvent.builder().sessionId(session.sessionId()).id(callId + "-started")
                .type(EventType.of("TAU.TOOL_STARTED")).build());
        String result = executeToolStreaming(name, arguments, listener);
        sessionService.appendEvent(SessionEvent.builder().sessionId(session.sessionId()).id(callId + "-completed")
                .type(EventType.of("TAU.TOOL_COMPLETED")).payload("result", result).build());
        return result;
    }

    private boolean checkApproval(
            AgentSession session,
            String toolName,
            String formattedArgs,
            ToolApprovalHandler approvalHandler,
            ToolExecutionListener toolListener) {
        if (session.isAutoApprove()) {
            toolListener.onToolApproval(toolName, ToolExecutionListener.ApprovalStatus.AUTO_APPROVED);
            return true;
        }
        if (session.isAlwaysAllowed(toolName)) {
            toolListener.onToolApproval(toolName, ToolExecutionListener.ApprovalStatus.SESSION_APPROVED);
            return true;
        }
        ToolApprovalHandler.ApprovalDecision decision =
                approvalHandler.requestApproval(toolName, formattedArgs);
        if (decision == ToolApprovalHandler.ApprovalDecision.ALWAYS) {
            session.allowAlways(toolName);
            toolListener.onToolApproval(toolName, ToolExecutionListener.ApprovalStatus.USER_APPROVED);
            return true;
        }
        if (decision == ToolApprovalHandler.ApprovalDecision.YES) {
            toolListener.onToolApproval(toolName, ToolExecutionListener.ApprovalStatus.USER_APPROVED);
            return true;
        }
        toolListener.onToolApproval(toolName, ToolExecutionListener.ApprovalStatus.USER_DECLINED);
        return false;
    }

    private String executeTool(String toolName, String rawArguments) {
        ToolCallback callback = toolCallbackByName.get(toolName);
        if (callback == null) {
            return toErrorJson("Unknown tool: " + toolName);
        }
        try {
            return callback.call(rawArguments);
        } catch (Exception ex) {
            return toErrorJson("Tool '%s' failed: %s".formatted(toolName, ex.getMessage()));
        }
    }

    /**
     * Executes a tool, routing {@code bash} output through the shared sink so the active
     * {@link ToolExecutionListener} can stream it live. Other tools run unchanged.
     */
    private String executeToolStreaming(String toolName, String rawArguments, ToolExecutionListener listener) {
        if (!"bash".equals(toolName)) {
            return executeTool(toolName, rawArguments);
        }
        bashOutputSink.attach(chunk -> listener.onToolOutputStream(toolName, chunk));
        try {
            return executeTool(toolName, rawArguments);
        } finally {
            bashOutputSink.detach();
        }
    }

    /**
     * Augments the arguments shown in an approval prompt with a diff preview for file mutations,
     * so the user sees exactly what will change before approving. Falls back to the plain
     * formatted arguments whenever no preview can be built.
     */
    private String approvalArgumentsWithPreview(String toolName, String rawArguments, String formattedArguments) {
        String preview = ChangePreview.build(sandbox, toolName, rawArguments, jsonMapper);
        return preview == null || preview.isBlank() ? formattedArguments : formattedArguments + "\n" + preview;
    }

    private record ToolResultSummary(String text, boolean error) {}

    private ToolResultSummary summarizeToolResult(String toolName, String resultJson) {
        if (resultJson == null || resultJson.isBlank()) {
            return new ToolResultSummary("done", false);
        }
        try {
            JsonNode node = jsonMapper.readTree(resultJson);
            String errorText = node.path("error").asString("");
            if (!errorText.isBlank()) {
                return new ToolResultSummary(truncateSingleLine(errorText, 120), true);
            }
            return switch (toolName) {
                case "readFile" -> {
                    int start = node.path("startLine").asInt(0);
                    int end = node.path("endLine").asInt(0);
                    int total = node.path("totalLines").asInt(0);
                    yield new ToolResultSummary(
                            "lines " + start + "-" + end + " of " + total, false);
                }
                case "writeFile" -> {
                    boolean success = node.path("success").asBoolean(true);
                    if (!success) {
                        yield new ToolResultSummary(
                                truncateSingleLine(node.path("message").asString("write failed"), 120), true);
                    }
                    int bytes = node.path("bytesWritten").asInt(0);
                    yield new ToolResultSummary("wrote " + bytes + " bytes", false);
                }
                case "editFile" -> {
                    boolean success = node.path("success").asBoolean(true);
                    String msg = truncateSingleLine(node.path("message").asString(success ? "edited" : "edit failed"), 120);
                    yield new ToolResultSummary(msg, !success);
                }
                case "listFiles" -> {
                    int count = node.path("count").asInt(0);
                    yield new ToolResultSummary(count + (count == 1 ? " entry" : " entries"), false);
                }
                case "searchText" -> {
                    int matches = node.path("matchCount").asInt(0);
                    yield new ToolResultSummary(matches + (matches == 1 ? " match" : " matches"), false);
                }
                case "bash" -> {
                    if (node.path("timedOut").asBoolean(false)) {
                        yield new ToolResultSummary("timed out", true);
                    }
                    int exitCode = node.path("exitCode").asInt(0);
                    String output = node.path("output").asString("");
                    String preview = firstNonBlankLine(output, 80);
                    String text = "exit " + exitCode + (preview.isEmpty() ? "" : " · " + preview);
                    yield new ToolResultSummary(text, exitCode != 0);
                }
                case "gitStatus" -> {
                    int changes = node.path("changeCount").asInt(0);
                    String branch = node.path("branch").asString("");
                    if (!branch.isEmpty()) {
                        yield new ToolResultSummary(
                                branch + " · " + changes + (changes == 1 ? " change" : " changes"), false);
                    }
                    yield new ToolResultSummary(changes + (changes == 1 ? " change" : " changes"), false);
                }
                case "gitDiff" -> {
                    int diffChars = node.path("diffChars").asInt(0);
                    if (diffChars == 0) {
                        yield new ToolResultSummary("no changes", false);
                    }
                    long lines = node.path("diff").asString("").lines().count();
                    yield new ToolResultSummary(lines + (lines == 1 ? " diff line" : " diff lines"), false);
                }
                default -> new ToolResultSummary("done", false);
            };
        } catch (Exception ex) {
            return new ToolResultSummary("done", false);
        }
    }

    private static String firstNonBlankLine(String text, int maxLen) {
        if (text == null || text.isBlank()) {
            return "";
        }
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                return truncateSingleLine(trimmed, maxLen);
            }
        }
        return "";
    }

    private static String truncateSingleLine(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String single = text.replaceAll("\\s+", " ").trim();
        if (single.length() <= maxLen) {
            return single;
        }
        return single.substring(0, Math.max(1, maxLen - 3)) + "...";
    }

    public String buildReadOnlySummary(String toolName, String rawArgs) {
        try {
            JsonNode node = jsonMapper.readTree(rawArgs);
            return switch (toolName) {
                case "readFile" -> "Reading " + node.path("path").asString("file") + "...";
                case "listFiles" -> {
                    String dir = node.path("directory").asString(".");
                    yield "Listing files in " + (dir.isBlank() ? "." : dir) + "...";
                }
                case "searchText" -> "Searching for \"" + node.path("query").asString("") + "\"...";
                case "gitStatus" -> "Checking git status...";
                case "gitDiff" -> "Showing git diff...";
                default -> "Running " + toolName + "...";
            };
        } catch (Exception ex) {
            return "Running " + toolName + "...";
        }
    }

    private void updateActiveTargetPathFromArgs(AgentSession session, String rawArgs) {
        try {
            JsonNode node = jsonMapper.readTree(rawArgs);
            String candidate = null;
            if (node.hasNonNull("path")) {
                candidate = node.get("path").asString();
            } else if (node.hasNonNull("directory")) {
                candidate = node.get("directory").asString();
            }
            if (candidate != null && !candidate.isBlank()) {
                Path resolved = sandbox.resolveSafe(candidate, true);
                if (sandbox.isWithinWorkspace(resolved)) {
                    session.setActiveTargetPath(resolved);
                }
            }
        } catch (Exception ignored) {
            // Keep previous target path on invalid/out-of-sandbox args
        }
    }

    private String formatJson(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return "{}";
        }
        try {
            JsonNode tree = jsonMapper.readTree(rawJson);
            return jsonMapper.writeValueAsString(tree);
        } catch (Exception ex) {
            return rawJson.replaceAll("[\\r\\n]+", " ").trim();
        }
    }

    private String buildCancelledResponse(String toolName) {
        return jsonMapper.writeValueAsString(Map.of("cancelled", true, "tool", toolName,
                "message", "Turn cancelled by user before tool '" + toolName + "' executed."));
}

    private String buildDeclinedResponse(String toolName) {
        return jsonMapper.writeValueAsString(Map.of("declined", true, "tool", toolName,
                "message", "User declined execution of tool '" + toolName
                        + "'. Do not assume it succeeded; adapt your plan or ask the user."));
}

    private String toErrorJson(String message) {
        return jsonMapper.writeValueAsString(Map.of("error", message));
}
}
