package dev.tau.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.tau.agent.AgentLoopService;
import dev.tau.agent.AgentSession;
import dev.tau.agent.ToolApprovalHandler.ApprovalDecision;
import dev.tau.cli.TauReplRunner;
import dev.tau.config.ModelClientRegistry.ModelDescriptor;
import dev.tau.config.ModelConfig.Provider;
import dev.tau.tools.CodingTools;
import dev.tau.tools.WorkspaceSandbox;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.support.ToolCallbacks;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GatewayDiscoveryAndAuthTests {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void oauthTokenProviderCachesAndRefreshesBeforeExpiry() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        List<String> capturedAuthHeaders = new ArrayList<>();
        List<String> capturedBodies = new ArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", exchange -> {
            int count = tokenRequests.incrementAndGet();
            capturedAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJson(
                    exchange,
                    200,
                    "{\"access_token\":\"jwt-token-" + count + "\",\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        server.start();

        try {
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/oauth2/token";
            OAuthClientConfig config = new OAuthClientConfig(tokenUrl, "tau", "super-secret", "models.invoke", 60);

            AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-13T00:00:00Z"));
            Clock mutableClock = new Clock() {
                @Override
                public ZoneOffset getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now.get();
                }
            };

            OAuthTokenProvider provider =
                    new OAuthTokenProvider(config, HttpClient.newHttpClient(), JSON_MAPPER, mutableClock);

            assertThat(provider.getAccessToken()).isEqualTo("jwt-token-1");
            assertThat(provider.getAccessToken()).isEqualTo("jwt-token-1");
            assertThat(tokenRequests.get()).isEqualTo(1);

            // Still outside 60s refresh window (239s elapsed of 300s)
            now.set(Instant.parse("2026-12-13T00:03:59Z"));
            assertThat(provider.getAccessToken()).isEqualTo("jwt-token-1");
            assertThat(tokenRequests.get()).isEqualTo(1);

            // Enters 60s refresh window -> refreshes transparently
            now.set(Instant.parse("2026-12-13T00:04:01Z"));
            assertThat(provider.getAccessToken()).isEqualTo("jwt-token-2");
            assertThat(tokenRequests.get()).isEqualTo(2);

            String expectedBasic = "Basic "
                    + Base64.getEncoder().encodeToString("tau:super-secret".getBytes(StandardCharsets.UTF_8));
            assertThat(capturedAuthHeaders).containsOnly(expectedBasic);
            assertThat(capturedBodies).containsOnly("grant_type=client_credentials&scope=models.invoke");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gatewayDiscoversModelsExcludesFilteredOwnersRefreshesAndAuthenticatesStreamingAndCompaction() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicBoolean includeExtraModel = new AtomicBoolean(false);
        List<String> modelListAuthHeaders = new ArrayList<>();
        List<String> chatAuthHeaders = new ArrayList<>();
        List<String> chatModels = new ArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", exchange -> {
            int n = tokenRequests.incrementAndGet();
            writeJson(
                    exchange,
                    200,
                    "{\"access_token\":\"gateway-jwt-" + n + "\",\"token_type\":\"Bearer\",\"expires_in\":900}");
        });
        server.createContext("/v1/models", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            modelListAuthHeaders.add(auth);
            if (!"Bearer gateway-jwt-1".equals(auth)) {
                writeJson(exchange, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            String extra = includeExtraModel.get()
                    ? ",{\"id\":\"new-fast-model\",\"object\":\"model\",\"owned_by\":\"ollama\"}"
                    : "";
            writeJson(
                    exchange,
                    200,
                    """
                    {
                      "object": "list",
                      "data": [
                        {"id": "deepseek-ai/DeepSeek-V4-Flash-Vision-Exp", "object": "model", "owned_by": "openai"},
                        {"id": "qwen3.8-27b", "object": "model", "owned_by": "openai"},
                        {"id": "Qwen4-35B-A3B", "object": "model", "owned_by": "openai"},
                        {"id": "gemma4:31b-mlx", "object": "model", "owned_by": "ollama"},
                        {"id": "internal-router", "object": "model", "owned_by": "internal-bot"},
                        {"id": "telemetry-agent", "object": "model", "owned_by": "internal-bot"}%s
                      ]
                    }
                    """
                            .formatted(extra));
        });
        server.createContext("/v1/chat/completions", exchange -> {
            chatAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode json = JSON_MAPPER.readTree(body);
            String model = json.path("model").asString();
            chatModels.add(model);
            if (!json.path("stream").asBoolean(false)) {
                writeJson(
                        exchange,
                        200,
                        """
                        {"id":"chatcmpl-sum","object":"chat.completion","created":1700000010,"model":"%s","choices":[{"index":0,"message":{"role":"assistant","content":"Gateway summary."},"finish_reason":"stop"}],"usage":{"prompt_tokens":20,"completion_tokens":5,"total_tokens":25}}
                        """
                                .formatted(model));
                return;
            }
            String sse = """
                    data: {"id":"chatcmpl-gw","object":"chat.completion.chunk","created":1700000000,"model":"%s","choices":[{"index":0,"delta":{"role":"assistant","content":"Hello from %s!"},"finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":4,"total_tokens":16}}

                    data: [DONE]

                    """
                    .formatted(model, model);
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/oauth2/token";

            OAuthClientConfig oauth = new OAuthClientConfig(tokenUrl, "tau", "secret-123", "models.invoke");
            Map<String, ModelConfig> gatewayOverrides = Map.of(
                    "deepseek-ai/DeepSeek-V4-Flash-Vision-Exp",
                    new ModelConfig(Provider.OPENAI, null, null, null, null, null, null, null, null, 1_048_576));
            GatewayConfig gateway = new GatewayConfig(
                    baseUrl,
                    null,
                    oauth,
                    Boolean.TRUE,
                    List.of(),
                    List.of("internal-bot"),
                    List.of(),
                    List.of(),
                    null,
                    null,
                    null,
                    Map.of("X-Client", "tau"),
                    null,
                    gatewayOverrides);

            Map<String, ModelConfig> explicitModels = new LinkedHashMap<>();
            explicitModels.put(
                    "qwen3.8",
                    new ModelConfig(
                            Provider.OPENAI,
                            "qwen3.8-27b",
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            131_072,
                            "agentgateway",
                            null));
            explicitModels.put(
                    "forbidden-alias",
                    new ModelConfig(
                            Provider.OPENAI,
                            "internal-router",
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            "agentgateway",
                            null));

            SessionProperties sessionProps = new SessionProperties(
                    tempDir.resolve("sessions").toString(),
                    new SessionProperties.CompactionProperties(true, 0, 1, 0, 1, "", 0));
            TauProperties properties = new TauProperties(
                    "qwen3.8",
                    tempDir.toString(),
                    10,
                    10,
                    10_000,
                    500,
                    100,
                    explicitModels,
                    List.of(),
                    sessionProps,
                    Map.of("agentgateway", gateway));

            WorkspaceSandbox sandbox = new WorkspaceSandbox(tempDir);
            CodingTools codingTools = new CodingTools(sandbox, properties);
            SessionService sessionService = DefaultSessionService.builder()
                    .sessionRepository(InMemorySessionRepository.builder().build())
                    .build();
            ChatClient dummyAnthropic = ChatClient.builder(stubChatModel()).build();

            ModelClientRegistry registry = new ModelClientRegistry(
                    dummyAnthropic,
                    null,
                    properties,
                    null,
                    List.of(ToolCallbacks.from(codingTools)),
                    sandbox,
                    ObservationRegistry.NOOP,
                    "not-set",
                    name -> "OPENAI_API_KEY".equals(name) ? "should-never-be-used" : null,
                    JSON_MAPPER,
                    null);

            // 1. Discovery includes all non-excluded models and applies overrides
            var discoveryResults = registry.gatewayDiscoveryResults();
            assertThat(discoveryResults).hasSize(1);
            assertThat(discoveryResults.getFirst().included())
                    .extracting(GatewayModelDiscovery.DiscoveredModel::id)
                    .containsExactly(
                            "deepseek-ai/DeepSeek-V4-Flash-Vision-Exp",
                            "gemma4:31b-mlx",
                            "qwen3.8-27b",
                            "Qwen4-35B-A3B");
            assertThat(discoveryResults.getFirst().excludedReasons())
                    .containsKeys("internal-router", "telemetry-agent");

            ModelDescriptor deepseek = registry.describe("deepseek-ai/DeepSeek-V4-Flash-Vision-Exp");
            assertThat(deepseek.provider()).isEqualTo(Provider.OPENAI);
            assertThat(deepseek.gatewayName()).isEqualTo("agentgateway");
            assertThat(deepseek.contextWindow()).isEqualTo(1_048_576);
            assertThat(registry.missingApiKeyMessage("deepseek-ai/DeepSeek-V4-Flash-Vision-Exp")).isEmpty();

            // Case-insensitive lookup resolves canonical discovered ID
            ModelDescriptor qwen4 = registry.describe("qwen4-35b-a3b");
            assertThat(qwen4.name()).isEqualTo("Qwen4-35B-A3B");
            assertThat(qwen4.modelId()).isEqualTo("Qwen4-35B-A3B");

            // 2. Excluded models (direct and aliased) are blocked everywhere
            assertThat(registry.excludedModelMessage("internal-router"))
                    .isPresent()
                    .get()
                    .asString()
                    .contains("excluded by gateway 'agentgateway'")
                    .contains("internal-bot");
            assertThat(registry.missingApiKeyMessage("telemetry-agent")).isPresent();
            assertThat(registry.excludedModelMessage("forbidden-alias")).isPresent();
            assertThatThrownBy(() -> registry.resolve("internal-router"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("excluded by gateway 'agentgateway'");
            assertThatThrownBy(() -> registry.resolve("forbidden-alias"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("internal-router");

            // 3. Streaming chat and non-streaming compaction send the OAuth2 Bearer JWT (not OPENAI_API_KEY)
            AgentLoopService loopService = new AgentLoopService(
                    registry,
                    sessionService,
                    List.of(ToolCallbacks.from(codingTools)),
                    JSON_MAPPER,
                    sandbox,
                    properties);

            AgentSession session = new AgentSession("qwen3.8", sandbox.root());
            StringWriter aliasOut = new StringWriter();
            loopService.runTurn(session, "Hi", (t, a) -> ApprovalDecision.YES, new PrintWriter(aliasOut, true));
            assertThat(aliasOut.toString()).contains("Hello from qwen3.8-27b!");

            session.setActiveModel("gemma4:31b-mlx");
            StringWriter discoveredOut = new StringWriter();
            loopService.runTurn(session, "Hi again", (t, a) -> ApprovalDecision.YES, new PrintWriter(discoveredOut, true));
            assertThat(discoveredOut.toString()).contains("Hello from gemma4:31b-mlx!");

            var compacted = loopService.compactSession(session, 1);
            assertThat(compacted.isUnchanged()).isFalse();

            assertThat(tokenRequests.get()).isEqualTo(1);
            assertThat(modelListAuthHeaders).containsExactly("Bearer gateway-jwt-1");
            assertThat(chatAuthHeaders).containsOnly("Bearer gateway-jwt-1");
            assertThat(chatModels).containsExactly("qwen3.8-27b", "gemma4:31b-mlx", "gemma4:31b-mlx");

            // 4. REPL /model lists discovered models, blocks excluded ones, and supports /model refresh
            TauReplRunner runner = new TauReplRunner(
                    loopService, null, sandbox, properties, registry, sessionService, InMemorySessionRepository.builder().build());

            StringWriter listOut = new StringWriter();
            runner.handleModelCommand("", session, new PrintWriter(listOut, true));
            assertThat(listOut.toString())
                    .contains("Gateway 'agentgateway'")
                    .contains("4 models, 2 excluded")
                    .contains("Qwen4-35B-A3B")
                    .doesNotContain("internal-router")
                    .doesNotContain("telemetry-agent");

            StringWriter rejectOut = new StringWriter();
            runner.handleModelCommand("internal-router", session, new PrintWriter(rejectOut, true));
            assertThat(rejectOut.toString()).contains("excluded by gateway 'agentgateway'");
            assertThat(session.activeModel()).isEqualTo("gemma4:31b-mlx");

            StringWriter switchOut = new StringWriter();
            runner.handleModelCommand("qwen4-35b-a3b", session, new PrintWriter(switchOut, true));
            assertThat(session.activeModel()).isEqualTo("Qwen4-35B-A3B");

            includeExtraModel.set(true);
            StringWriter refreshOut = new StringWriter();
            runner.handleModelCommand("refresh", session, new PrintWriter(refreshOut, true));
            assertThat(refreshOut.toString())
                    .contains("Refreshed gateway 'agentgateway': 5 models (2 excluded)")
                    .contains("new-fast-model");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gatewayHandlesDiscoveryErrorsAndIncompleteOAuthGracefully() {
        OAuthClientConfig incompleteOAuth = new OAuthClientConfig("https://auth.example/oauth2/token", "tau", "", null);
        GatewayConfig brokenGateway = new GatewayConfig(
                "http://127.0.0.1:1/v1",
                null,
                incompleteOAuth,
                List.of("internal-bot"),
                List.of("internal-*"));

        TauProperties properties = new TauProperties(
                "claude-sonnet-4-6",
                tempDir.toString(),
                10,
                10,
                10_000,
                500,
                100,
                Map.of(
                        "gw-alias",
                        new ModelConfig(
                                Provider.OPENAI,
                                "qwen3.8-27b",
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                "agentgateway",
                                null)),
                List.of(),
                SessionProperties.defaults(),
                Map.of("agentgateway", brokenGateway));

        ModelClientRegistry registry = new ModelClientRegistry(
                ChatClient.builder(stubChatModel()).build(),
                null,
                properties,
                null,
                null,
                null,
                ObservationRegistry.NOOP,
                "sk-ant-valid",
                name -> null,
                JSON_MAPPER,
                null);

        var results = registry.gatewayDiscoveryResults();
        assertThat(results).singleElement().satisfies(result -> {
            assertThat(result.hasError()).isTrue();
            assertThat(result.errorMessage()).contains("client-secret");
        });
        assertThat(registry.missingApiKeyMessage("gw-alias"))
                .isPresent()
                .get()
                .asString()
                .contains("Incomplete OAuth configuration")
                .contains("client-secret");
        // Static exclude-models pattern still blocks even when /v1/models discovery failed
        assertThat(registry.excludedModelMessage("internal-router"))
                .isPresent()
                .get()
                .asString()
                .contains("internal-*");
    }

    private static void writeJson(HttpExchange exchange, int status, String payload) throws IOException {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static ChatModel stubChatModel() {
        return new ChatModel() {
            @Override
            public ChatResponse call(org.springframework.ai.chat.prompt.Prompt prompt) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
            }

            @Override
            public Flux<ChatResponse> stream(org.springframework.ai.chat.prompt.Prompt prompt) {
                return Flux.just(call(prompt));
            }
        };
    }
}
