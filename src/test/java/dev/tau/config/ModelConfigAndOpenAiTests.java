package dev.tau.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.tau.agent.AgentLoopService;
import dev.tau.agent.AgentSession;
import dev.tau.agent.ToolApprovalHandler.ApprovalDecision;
import dev.tau.config.ModelConfig.Provider;
import dev.tau.tools.CodingTools;
import dev.tau.tools.WorkspaceSandbox;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.autoconfigure.agents.advisor.AgentsMdSystemAdvisor;
import org.springframework.ai.autoconfigure.agents.parser.AgentsMdDocument;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.support.ToolCallbacks;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ModelConfigAndOpenAiTests {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void apiKeyValidationHandlesAnthropicDefaultOpenAiAndLocalEndpoints() {
        Map<String, ModelConfig> models = new LinkedHashMap<>();
        models.put("gpt-no-key", openAiModel("gpt-4o", null, null, null));
        models.put("gpt-with-key", openAiModel("gpt-4o", null, "sk-explicit", null));
        models.put("ollama-local", openAiModel("qwen2.5-coder:32b", "http://localhost:11434/v1", null, null));
        models.put("claude-alias", new ModelConfig(Provider.ANTHROPIC, "claude-opus-4-6", null, null, null, null, null, null));

        TauProperties properties = new TauProperties(
                "claude-sonnet-4-6", tempDir.toString(), 10, 10, 10_000, 500, 100, models);
        ChatClient dummyAnthropic = ChatClient.builder(stubChatModel("anthropic")).build();

        ModelClientRegistry withoutKeys = new ModelClientRegistry(
                dummyAnthropic,
                null,
                properties,
                null,
                List.of(),
                null,
                ObservationRegistry.NOOP,
                "not-set",
                name -> null,
                JSON_MAPPER,
                null);

        assertThat(withoutKeys.missingApiKeyMessage("claude-sonnet-4-6")).isPresent().get().asString()
                .contains("ANTHROPIC_API_KEY");
        assertThat(withoutKeys.missingApiKeyMessage("claude-alias")).isPresent();
        assertThat(withoutKeys.missingApiKeyMessage("gpt-no-key")).isPresent().get().asString()
                .contains("OPENAI_API_KEY");
        assertThat(withoutKeys.missingApiKeyMessage("gpt-with-key")).isEmpty();
        assertThat(withoutKeys.missingApiKeyMessage("ollama-local")).isEmpty();

        ModelClientRegistry withEnvKeys = new ModelClientRegistry(
                dummyAnthropic,
                null,
                properties,
                null,
                List.of(),
                null,
                ObservationRegistry.NOOP,
                "sk-ant-valid",
                name -> "OPENAI_API_KEY".equals(name) ? "sk-env-openai" : null,
                JSON_MAPPER,
                null);

        assertThat(withEnvKeys.missingApiKeyMessage("claude-sonnet-4-6")).isEmpty();
        assertThat(withEnvKeys.missingApiKeyMessage("gpt-no-key")).isEmpty();
        assertThat(withEnvKeys.resolveOpenAiApiKey(models.get("gpt-no-key"))).isEqualTo("sk-env-openai");
        // Never leak OPENAI_API_KEY to custom local OpenAI-compatible endpoints
        assertThat(withEnvKeys.resolveOpenAiApiKey(models.get("ollama-local"))).isEmpty();

        WorkspaceSandbox sandboxWithRoots =
                new WorkspaceSandbox(tempDir, List.of(tempDir.resolve("SharedNotes")));
        assertThat(TauClientConfig.buildSystemPrompt(sandboxWithRoots))
                .contains("Additional allowed roots:")
                .contains("SharedNotes");
    }

    @Test
    void availableModelNamesListsSwitchableProfilesAndDiscoveredGatewayModels() {
        GatewayConfig gateway =
                new GatewayConfig("http://localhost:9/v1", "sk-test", null, List.of(), List.of("gpt-4o*"));

        Map<String, ModelConfig> models = new LinkedHashMap<>();
        models.put("sonnet-alias", new ModelConfig(Provider.ANTHROPIC, "claude-sonnet-4-6", null, null, null, null, null, null));
        models.put(
                "gpt-4.1",
                new ModelConfig(Provider.OPENAI, "gpt-4.1", null, null, null, null, null, null, null, null, "gw", null));
        models.put(
                "blocked-gpt",
                new ModelConfig(Provider.OPENAI, "gpt-4o", null, null, null, null, null, null, null, null, "gw", null));

        TauProperties properties = new TauProperties(
                "sonnet-alias",
                tempDir.toString(),
                10,
                10,
                10_000,
                500,
                100,
                models,
                List.of(),
                SessionProperties.defaults(),
                Map.of("gw", gateway));

        GatewayModelDiscovery discovery = new GatewayModelDiscovery(JSON_MAPPER) {
            @Override
            public DiscoveryResult discover(String name, GatewayConfig gw, Supplier<String> bearerToken) {
                return new DiscoveryResult(
                        name,
                        List.of(
                                new DiscoveredModel(name, "gpt-4.1", "openai", gw.toModelConfig(name, "gpt-4.1", null)),
                                new DiscoveredModel(name, "qwen3-coder", "qwen", gw.toModelConfig(name, "qwen3-coder", null))),
                        Map.of("gpt-4o", "matches exclude-models pattern 'gpt-4o*'"),
                        null);
            }
        };

        ChatClient dummyAnthropic = ChatClient.builder(stubChatModel("anthropic")).build();
        ModelClientRegistry registry = new ModelClientRegistry(
                dummyAnthropic,
                null,
                properties,
                null,
                null,
                null,
                ObservationRegistry.NOOP,
                "sk-ant-test",
                name -> null,
                JSON_MAPPER,
                discovery);

        // Excluded gateway model is hidden, configured profiles come first, discovered IDs follow, dups collapse
        assertThat(registry.availableModelNames()).containsExactly("sonnet-alias", "gpt-4.1", "qwen3-coder");
    }

    @Test
    void streamsToolsAuthHeadersRoutingAndCompactionThroughOpenAiCompatibleEndpoint() throws Exception {
        Files.writeString(tempDir.resolve("hello.txt"), "Hello from local OpenAI-compatible server!");

        List<String> capturedBodies = new ArrayList<>();
        List<String> capturedAuthHeaders = new ArrayList<>();
        List<String> capturedCustomHeaders = new ArrayList<>();
        List<String> capturedTimeoutHeaders = new ArrayList<>();
        AtomicInteger streamingTurn = new AtomicInteger(0);

        HttpServer server = startStubServer(exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedBodies.add(body);
            capturedAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedCustomHeaders.add(exchange.getRequestHeaders().getFirst("X-Custom-Test"));
            capturedTimeoutHeaders.add(exchange.getRequestHeaders().getFirst("X-Stainless-Timeout"));

            boolean streaming = body.contains("\"stream\":true") || body.contains("\"stream\": true");
            if (!streaming) {
                writeResponse(
                        exchange,
                        "application/json",
                        """
                        {"id":"chatcmpl-sum1","object":"chat.completion","created":1700000011,"model":"qwen2.5-coder:32b","choices":[{"index":0,"message":{"role":"assistant","content":"Rolling summary of earlier turns."},"finish_reason":"stop"}],"usage":{"prompt_tokens":25,"completion_tokens":8,"total_tokens":33}}
                        """);
                return;
            }

            int turn = streamingTurn.getAndIncrement();
            String ssePayload = switch (turn) {
                case 0 -> """
                        data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,"model":"qwen2.5-coder:32b","x_provider_meta":"local","choices":[{"index":0,"delta":{"role":"assistant","reasoning":"checking file","tool_calls":[{"index":0,"id":"call_read_1","type":"function","function":{"name":"readFile","arguments":"{\\"path\\":\\"hello.txt\\"}"}}]},"finish_reason":null}]}

                        data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,"model":"qwen2.5-coder:32b","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

                        data: [DONE]

                        """;
                case 1 -> """
                        data: {"id":"chatcmpl-2","object":"chat.completion.chunk","created":1700000001,"model":"qwen2.5-coder:32b","x_provider_meta":"local","choices":[{"index":0,"delta":{"role":"assistant","content":"Result: "},"finish_reason":null}]}

                        data: {"id":"chatcmpl-2","object":"chat.completion.chunk","created":1700000001,"model":"qwen2.5-coder:32b","choices":[{"index":0,"delta":{"content":"OpenAI works!"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15,"x_cached":false}}

                        data: [DONE]

                        """;
                default -> """
                        data: {"id":"chatcmpl-3","object":"chat.completion.chunk","created":1700000002,"model":"gpt-4.1","choices":[{"index":0,"delta":{"role":"assistant","content":"Authenticated!"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}

                        data: [DONE]

                        """;
            };
            writeResponse(exchange, "text/event-stream", ssePayload);
        });

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            Map<String, ModelConfig> models = Map.of(
                    "local-qwen",
                    new ModelConfig(
                            Provider.OPENAI,
                            "qwen2.5-coder:32b",
                            baseUrl,
                            null,
                            1024,
                            null,
                            null,
                            Map.of("X-Custom-Test", "tau-test")),
                    "auth-gpt",
                    new ModelConfig(
                            Provider.OPENAI, "gpt-4.1", baseUrl, "sk-custom-token", null, 2048, null, null));

            SessionProperties sessionProps = new SessionProperties(
                    tempDir.resolve("sessions").toString(),
                    new SessionProperties.CompactionProperties(true, 0, 1, 0, 1, "", 0));
            TauProperties properties = new TauProperties(
                    "local-qwen", tempDir.toString(), 10, 10, 10_000, 500, 100, models, List.of(), sessionProps);

            WorkspaceSandbox sandbox = new WorkspaceSandbox(tempDir);
            CodingTools codingTools = new CodingTools(sandbox, properties);
            AgentsMdSystemAdvisor advisor =
                    AgentsMdSystemAdvisor.of(new AgentsMdDocument("# Workspace Rule\nBe accurate."));
            SessionService sessionService = DefaultSessionService.builder()
                    .sessionRepository(InMemorySessionRepository.builder().build())
                    .build();

            List<String> anthropicCalls = new ArrayList<>();
            var toolCallbacks = List.of(ToolCallbacks.from(codingTools));
            ChatClient anthropicClient = TauClientConfig.buildChatClient(
                    stubChatModel(prompt -> {
                        anthropicCalls.add(prompt.getOptions().getModel());
                        return Flux.just(new ChatResponse(
                                List.of(new Generation(new AssistantMessage("Anthropic reply")))));
                    }),
                    advisor,
                    toolCallbacks,
                    sandbox,
                    ObservationRegistry.NOOP);

            ModelClientRegistry registry = new ModelClientRegistry(
                    anthropicClient,
                    null,
                    properties,
                    advisor,
                    toolCallbacks,
                    sandbox,
                    ObservationRegistry.NOOP,
                    "sk-ant-test",
                    name -> "OPENAI_API_KEY".equals(name) ? "should-not-leak" : null,
                    JSON_MAPPER,
                    null);

            AgentLoopService loopService = new AgentLoopService(
                    registry,
                    sessionService,
                    toolCallbacks,
                    JSON_MAPPER,
                    sandbox,
                    properties);

            // 1. Local OpenAI-compatible model: streaming, tool call, headers, usage, AGENTS.md, no auth leak
            AgentSession session = new AgentSession("local-qwen", sandbox.root());
            StringWriter localOut = new StringWriter();
            loopService.runTurn(session, "Read hello.txt", (t, a) -> ApprovalDecision.YES, new PrintWriter(localOut, true));

            assertThat(localOut.toString()).contains("Reading hello.txt").contains("Result: OpenAI works!");
            assertThat(capturedBodies).hasSize(2);
            assertThat(capturedAuthHeaders).containsOnly((String) null);
            assertThat(capturedCustomHeaders).containsOnly("tau-test");
            assertThat(capturedTimeoutHeaders).containsOnly("600");

            JsonNode firstRequest = JSON_MAPPER.readTree(capturedBodies.get(0));
            assertThat(firstRequest.path("model").asString()).isEqualTo("qwen2.5-coder:32b");
            assertThat(firstRequest.path("max_tokens").asInt()).isEqualTo(1024);
            assertThat(firstRequest.path("stream_options").path("include_usage").asBoolean()).isTrue();
            assertThat(firstRequest.path("tools").size()).isEqualTo(6);
            assertThat(capturedBodies.get(0)).contains("Be accurate.");
            assertThat(capturedBodies.get(1)).contains("Hello from local OpenAI-compatible server!");
            assertThat(session.lastReportedContextTokens()).isEqualTo(15L);

            // 2. Authenticated OpenAI-compatible profile sends Bearer token
            session.setActiveModel("auth-gpt");
            StringWriter authOut = new StringWriter();
            loopService.runTurn(session, "Hi", (t, a) -> ApprovalDecision.YES, new PrintWriter(authOut, true));
            assertThat(authOut.toString()).contains("Authenticated!");
            assertThat(capturedAuthHeaders.get(2)).isEqualTo("Bearer sk-custom-token");

            // 3. Compaction against real OpenAiChatModel succeeds without ClassCastException
            session.setActiveModel("local-qwen");
            var compactionResult = loopService.compactSession(session, 1);
            assertThat(compactionResult.isUnchanged()).isFalse();
            assertThat(sessionService.getActiveMessages(session.sessionId()))
                    .extracting(Message::getText)
                    .anyMatch(text -> text != null && text.contains("Rolling summary of earlier turns."));

            JsonNode summaryRequest = JSON_MAPPER.readTree(capturedBodies.get(3));
            assertThat(summaryRequest.path("stream").asBoolean(false)).isFalse();
            assertThat(summaryRequest.path("model").asString()).isEqualTo("qwen2.5-coder:32b");

            // 4. Switching back to Anthropic in the same session routes to Anthropic client
            session.setActiveModel("claude-sonnet-4-6");
            StringWriter anthropicOut = new StringWriter();
            loopService.runTurn(
                    session, "Summarize", (t, a) -> ApprovalDecision.YES, new PrintWriter(anthropicOut, true));
            assertThat(anthropicOut.toString()).contains("Anthropic reply");
            assertThat(anthropicCalls).containsExactly("claude-sonnet-4-6");
        } finally {
            server.stop(0);
        }
    }

    private static ModelConfig openAiModel(String model, String baseUrl, String apiKey, Map<String, String> headers) {
        return new ModelConfig(Provider.OPENAI, model, baseUrl, apiKey, null, null, null, headers);
    }

    private static HttpServer startStubServer(HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", handler);
        server.start();
        return server;
    }

    private static void writeResponse(
            com.sun.net.httpserver.HttpExchange exchange, String contentType, String payload) throws IOException {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static ChatModel stubChatModel(String reply) {
        return stubChatModel(prompt ->
                Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(reply))))));
    }

    private static ChatModel stubChatModel(Function<Prompt, Flux<ChatResponse>> handler) {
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
