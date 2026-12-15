package dev.tau.config;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.OpenAIClientAsyncImpl;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.openai.credential.BearerTokenCredential;
import dev.tau.config.GatewayModelDiscovery.DiscoveredModel;
import dev.tau.config.GatewayModelDiscovery.DiscoveryResult;
import dev.tau.config.ModelConfig.Provider;
import dev.tau.tools.WorkspaceSandbox;
import io.micrometer.observation.ObservationRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.ai.autoconfigure.agents.advisor.AgentsMdSystemAdvisor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resolves configured model profiles (from {@code ~/.tau/config.yml} / {@link TauProperties#models()}),
 * gateway-discovered OpenAI-compatible models ({@link TauProperties#gateways()}), and fallback
 * Anthropic model IDs into lazily-cached {@link ChatClient} instances.
 */
public class ModelClientRegistry {

    private static final int DEFAULT_MAX_RETRIES = 2;

    private final ChatClient defaultAnthropicClient;
    private final ChatModel defaultAnthropicChatModel;
    private final TauProperties properties;
    private final AgentsMdSystemAdvisor agentsMdSystemAdvisor;
    private final List<ToolCallback> toolCallbacks;
    private final WorkspaceSandbox sandbox;
    private final ObservationRegistry observationRegistry;
    private final String anthropicApiKey;
    private final Function<String, String> envLookup;
    private final JsonMapper jsonMapper;
    private final GatewayModelDiscovery gatewayModelDiscovery;
    private final Map<String, CachedOpenAiEndpoint> openAiClientCache = new ConcurrentHashMap<>();
    private final Map<OAuthClientConfig, OAuthTokenProvider> oauthTokenProviders = new ConcurrentHashMap<>();

    private volatile GatewayCatalog gatewayCatalog;

    private record CachedOpenAiEndpoint(ChatModel chatModel, ChatClient chatClient) {}

    private record ExcludedGatewayModel(String gatewayName, String modelId, String reason) {}

    private record GatewayCatalog(
            List<DiscoveryResult> results,
            Map<String, DiscoveredModel> byExactId,
            Map<String, DiscoveredModel> byLowercaseId,
            Map<String, ExcludedGatewayModel> excludedByLowercaseId) {

        static final GatewayCatalog EMPTY = new GatewayCatalog(List.of(), Map.of(), Map.of(), Map.of());
    }

    public ModelClientRegistry(
            ChatClient defaultAnthropicClient,
            ChatModel defaultAnthropicChatModel,
            TauProperties properties,
            AgentsMdSystemAdvisor agentsMdSystemAdvisor,
            List<ToolCallback> toolCallbacks,
            WorkspaceSandbox sandbox,
            ObservationRegistry observationRegistry,
            String anthropicApiKey,
            Function<String, String> envLookup,
            JsonMapper jsonMapper,
            GatewayModelDiscovery gatewayModelDiscovery) {
        this.defaultAnthropicClient = Objects.requireNonNull(defaultAnthropicClient, "defaultAnthropicClient");
        this.defaultAnthropicChatModel = defaultAnthropicChatModel;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.agentsMdSystemAdvisor = agentsMdSystemAdvisor;
        this.toolCallbacks = toolCallbacks != null ? List.copyOf(toolCallbacks) : List.of();
        this.sandbox = sandbox;
        this.observationRegistry =
                observationRegistry != null ? observationRegistry : ObservationRegistry.NOOP;
        this.anthropicApiKey = anthropicApiKey;
        this.envLookup = envLookup != null ? envLookup : System::getenv;
        this.jsonMapper = jsonMapper != null ? jsonMapper : JsonMapper.builder().build();
        this.gatewayModelDiscovery =
                gatewayModelDiscovery != null ? gatewayModelDiscovery : new GatewayModelDiscovery(this.jsonMapper);
    }

    /**
     * Creates a lightweight registry backed by a single {@link ChatClient} (useful in unit tests).
     */
    public static ModelClientRegistry forSingleClient(ChatClient chatClient, TauProperties properties) {
        return forSingleClient(chatClient, null, properties);
    }

    /**
     * Creates a lightweight registry backed by a single {@link ChatClient} and optional {@link ChatModel}
     * (useful in unit tests exercising summarization compaction).
     */
    public static ModelClientRegistry forSingleClient(
            ChatClient chatClient, ChatModel chatModel, TauProperties properties) {
        return new ModelClientRegistry(
                chatClient,
                chatModel,
                properties,
                null,
                List.of(),
                null,
                ObservationRegistry.NOOP,
                "test-key",
                name -> null,
                null,
                null);
    }

    /**
     * Metadata describing a resolved model without eagerly creating any HTTP clients.
     */
    public record ModelDescriptor(
            String name,
            Provider provider,
            String modelId,
            String baseUrl,
            boolean configured,
            int contextWindow,
            String gatewayName,
            String ownedBy) {

        public ModelDescriptor(
                String name, Provider provider, String modelId, String baseUrl, boolean configured) {
            this(
                    name,
                    provider,
                    modelId,
                    baseUrl,
                    configured,
                    ModelConfig.defaultContextWindow(provider, modelId),
                    null,
                    null);
        }

        public ModelDescriptor(
                String name,
                Provider provider,
                String modelId,
                String baseUrl,
                boolean configured,
                int contextWindow) {
            this(name, provider, modelId, baseUrl, configured, contextWindow, null, null);
        }
    }

    /**
     * A resolved model ready for execution, pairing its {@link ModelDescriptor} with its
     * {@link ChatClient} and underlying {@link ChatModel}.
     */
    public record ResolvedModel(ModelDescriptor descriptor, ChatClient chatClient, ChatModel chatModel) {
        public ResolvedModel(ModelDescriptor descriptor, ChatClient chatClient) {
            this(descriptor, chatClient, null);
        }

        public String modelId() {
            return descriptor.modelId();
        }
    }

    /**
     * Returns metadata for the given profile name, discovered gateway model ID, or raw Anthropic model ID
     * without building an HTTP client.
     */
    public ModelDescriptor describe(String modelNameOrId) {
        String key = normalizeKey(modelNameOrId);
        ModelConfig explicit = properties.models().get(key);
        if (explicit != null) {
            ModelConfig effective = resolveEffectiveExplicitConfig(key, explicit);
            return new ModelDescriptor(
                    key,
                    effective.provider(),
                    effective.resolvedModelId(key),
                    effective.resolvedBaseUrl(),
                    true,
                    effective.resolvedContextWindow(key),
                    effective.gateway(),
                    null);
        }

        DiscoveredModel discovered = findDiscoveredModel(key);
        if (discovered != null) {
            ModelConfig config = discovered.config();
            return new ModelDescriptor(
                    discovered.id(),
                    config.provider(),
                    config.resolvedModelId(discovered.id()),
                    config.resolvedBaseUrl(),
                    true,
                    config.resolvedContextWindow(discovered.id()),
                    discovered.gatewayName(),
                    discovered.ownedBy());
        }

        return new ModelDescriptor(
                key,
                Provider.ANTHROPIC,
                key,
                null,
                false,
                ModelConfig.defaultContextWindow(Provider.ANTHROPIC, key),
                null,
                null);
    }

    /**
     * Resolves the given profile name, discovered gateway model ID, or raw Anthropic model ID
     * into an executable {@link ResolvedModel}.
     */
    public ResolvedModel resolve(String modelNameOrId) {
        String key = normalizeKey(modelNameOrId);
        Optional<String> exclusion = excludedModelMessage(key);
        if (exclusion.isPresent()) {
            throw new IllegalArgumentException(exclusion.get());
        }

        ModelConfig explicit = properties.models().get(key);
        if (explicit != null) {
            ModelConfig effective = resolveEffectiveExplicitConfig(key, explicit);
            if (effective.gateway() != null && !properties.gateways().containsKey(effective.gateway())) {
                throw new IllegalArgumentException(
                        "Model '" + key + "' references unknown gateway '" + effective.gateway() + "'.");
            }
            ModelDescriptor descriptor = describe(key);
            if (effective.provider() == Provider.ANTHROPIC) {
                return new ResolvedModel(descriptor, defaultAnthropicClient, defaultAnthropicChatModel);
            }
            CachedOpenAiEndpoint cached = openAiClientCache.computeIfAbsent(
                    descriptor.name(), name -> buildOpenAiEndpoint(name, effective));
            return new ResolvedModel(descriptor, cached.chatClient(), cached.chatModel());
        }

        DiscoveredModel discovered = findDiscoveredModel(key);
        if (discovered != null) {
            ModelDescriptor descriptor = describe(discovered.id());
            CachedOpenAiEndpoint cached = openAiClientCache.computeIfAbsent(
                    descriptor.name(), name -> buildOpenAiEndpoint(name, discovered.config()));
            return new ResolvedModel(descriptor, cached.chatClient(), cached.chatModel());
        }

        ModelDescriptor descriptor = describe(key);
        return new ResolvedModel(descriptor, defaultAnthropicClient, defaultAnthropicChatModel);
    }

    /**
     * Returns all named model profiles configured under {@code tau.models}.
     */
    public Map<String, ModelConfig> configuredModels() {
        return properties.models();
    }

    /**
     * Returns every model name the user can switch to via {@code /model}: non-excluded
     * {@code tau.models} profile names followed by gateway-discovered model IDs, de-duplicated.
     */
    public List<String> availableModelNames() {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (String name : properties.models().keySet()) {
            if (excludedModelMessage(name).isEmpty()) {
                names.add(name);
            }
        }
        for (DiscoveryResult result : gatewayDiscoveryResults()) {
            for (DiscoveredModel model : result.included()) {
                names.add(model.id());
            }
        }
        return List.copyOf(names);
    }

    /**
     * Returns all configured model gateways declared under {@code tau.gateways}.
     */
    public Map<String, GatewayConfig> configuredGateways() {
        return properties.gateways();
    }

    /**
     * Returns the latest discovery results for all configured gateways, running discovery lazily once.
     */
    public List<DiscoveryResult> gatewayDiscoveryResults() {
        return ensureGatewayCatalog().results();
    }

    /**
     * Re-queries all configured gateways' {@code /models} endpoints and clears cached OpenAI endpoints.
     */
    public synchronized List<DiscoveryResult> refreshGateways() {
        openAiClientCache.clear();
        gatewayCatalog = buildGatewayCatalog();
        return gatewayCatalog.results();
    }

    /**
     * Returns an explanatory error message if the requested model is explicitly excluded by a configured gateway.
     */
    public Optional<String> excludedModelMessage(String modelNameOrId) {
        if (properties.gateways().isEmpty()) {
            return Optional.empty();
        }
        String key = normalizeKey(modelNameOrId);
        ModelConfig explicit = properties.models().get(key);
        if (explicit != null) {
            if (explicit.gateway() == null) {
                return Optional.empty();
            }
            GatewayConfig gateway = properties.gateways().get(explicit.gateway());
            if (gateway == null) {
                return Optional.empty();
            }
            String targetModelId = explicit.resolvedModelId(key);
            Optional<String> staticExclusion = gateway.modelIdExclusionReason(targetModelId);
            if (staticExclusion.isPresent()) {
                return Optional.of("Model '"
                        + targetModelId
                        + "' is excluded by gateway '"
                        + explicit.gateway()
                        + "' ("
                        + staticExclusion.get()
                        + ").");
            }
            GatewayCatalog catalog = ensureGatewayCatalog();
            ExcludedGatewayModel discoveredExclusion =
                    catalog.excludedByLowercaseId().get(targetModelId.toLowerCase(Locale.ROOT));
            if (discoveredExclusion != null && discoveredExclusion.gatewayName().equals(explicit.gateway())) {
                return Optional.of("Model '"
                        + targetModelId
                        + "' is excluded by gateway '"
                        + discoveredExclusion.gatewayName()
                        + "' ("
                        + discoveredExclusion.reason()
                        + ").");
            }
            return Optional.empty();
        }

        GatewayCatalog catalog = ensureGatewayCatalog();
        String lowerKey = key.toLowerCase(Locale.ROOT);
        if (catalog.byExactId().containsKey(key) || catalog.byLowercaseId().containsKey(lowerKey)) {
            return Optional.empty();
        }
        ExcludedGatewayModel excluded = catalog.excludedByLowercaseId().get(lowerKey);
        if (excluded != null) {
            return Optional.of("Model '"
                    + excluded.modelId()
                    + "' is excluded by gateway '"
                    + excluded.gatewayName()
                    + "' ("
                    + excluded.reason()
                    + ").");
        }
        for (Map.Entry<String, GatewayConfig> entry : properties.gateways().entrySet()) {
            for (String pattern : entry.getValue().excludeModels()) {
                if (GatewayConfig.matchesPattern(key, pattern)) {
                    return Optional.of("Model '"
                            + key
                            + "' is excluded by gateway '"
                            + entry.getKey()
                            + "' (matches exclude-models pattern '"
                            + pattern
                            + "').");
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Checks whether the given model is allowed and has its required authentication credentials available.
     * Custom OpenAI-compatible endpoints (e.g. Ollama, LM Studio, local vLLM) do not require a key.
     */
    public Optional<String> missingApiKeyMessage(String modelNameOrId) {
        String key = normalizeKey(modelNameOrId);
        Optional<String> exclusion = excludedModelMessage(key);
        if (exclusion.isPresent()) {
            return exclusion;
        }

        ModelConfig explicit = properties.models().get(key);
        if (explicit != null) {
            if (explicit.gateway() != null && !properties.gateways().containsKey(explicit.gateway())) {
                return Optional.of(
                        "Model '" + key + "' references unknown gateway '" + explicit.gateway() + "'.");
            }
            ModelConfig effective = resolveEffectiveExplicitConfig(key, explicit);
            return validateModelCredentials(key, effective);
        }

        DiscoveredModel discovered = findDiscoveredModel(key);
        if (discovered != null) {
            return validateModelCredentials(discovered.id(), discovered.config());
        }

        if (!isPresentKey(anthropicApiKey)) {
            return Optional.of(
                    "ANTHROPIC_API_KEY is not set. Export ANTHROPIC_API_KEY or switch to a configured OpenAI-compatible model with /model.");
        }
        return Optional.empty();
    }

    /**
     * Returns the default user configuration directory ({@code ~/.tau}).
     */
    public static Path userConfigDir() {
        return Path.of(System.getProperty("user.home", "."), ".tau");
    }

    /**
     * Returns the default user configuration file path ({@code ~/.tau/config.yml}).
     */
    public static Path userConfigPath() {
        return userConfigDir().resolve("config.yml");
    }

    private Optional<String> validateModelCredentials(String key, ModelConfig config) {
        if (config.provider() == Provider.ANTHROPIC) {
            if (!isPresentKey(anthropicApiKey)) {
                return Optional.of(
                        "ANTHROPIC_API_KEY is not set. Export ANTHROPIC_API_KEY or switch to a configured OpenAI-compatible model with /model.");
            }
            return Optional.empty();
        }
        if (config.auth() != null && config.auth().hasAnyField()) {
            if (!config.auth().isConfigured()) {
                String scope = config.gateway() != null
                        ? "gateway '" + config.gateway() + "'"
                        : "model '" + key + "'";
                return Optional.of("Incomplete OAuth configuration for "
                        + scope
                        + " (missing: "
                        + config.auth().missingFieldsSummary()
                        + ").");
            }
            return Optional.empty();
        }
        if (config.isDefaultOpenAiEndpoint()) {
            String resolvedKey = resolveOpenAiApiKey(config);
            if (!isPresentKey(resolvedKey)) {
                return Optional.of(
                        "No API key configured for OpenAI model '"
                                + key
                                + "'. Export OPENAI_API_KEY or set tau.models."
                                + key
                                + ".api-key in ~/.tau/config.yml.");
            }
        }
        return Optional.empty();
    }

    private CachedOpenAiEndpoint buildOpenAiEndpoint(String profileName, ModelConfig config) {
        OpenAiChatOptions.Builder optionsBuilder = OpenAiChatOptions.builder()
                .baseUrl(config.resolvedBaseUrl())
                .model(config.resolvedModelId(profileName))
                .timeout(config.resolvedTimeout())
                .streamUsage(true);

        if (config.maxTokens() != null && config.maxTokens() > 0) {
            optionsBuilder.maxTokens(config.maxTokens());
        }
        if (config.maxCompletionTokens() != null && config.maxCompletionTokens() > 0) {
            optionsBuilder.maxCompletionTokens(config.maxCompletionTokens());
        }
        if (config.organizationId() != null && !config.organizationId().isBlank()) {
            optionsBuilder.organizationId(config.organizationId().trim());
        }
        if (!config.headers().isEmpty()) {
            optionsBuilder.customHeaders(config.headers());
        }

        OpenAiChatModel openAiChatModel;
        if (config.auth() != null && config.auth().isConfigured()) {
            OAuthTokenProvider tokenProvider = tokenProviderFor(config.auth());
            ClientOptions clientOptions = buildOAuthClientOptions(config, tokenProvider);
            OpenAIClient syncClient = new OpenAIClientImpl(clientOptions);
            OpenAIClientAsync asyncClient = new OpenAIClientAsyncImpl(clientOptions);
            openAiChatModel = OpenAiChatModel.builder()
                    .openAiClient(syncClient)
                    .openAiClientAsync(asyncClient)
                    .options(optionsBuilder.build())
                    .observationRegistry(observationRegistry)
                    .build();
        } else {
            optionsBuilder.apiKey(resolveOpenAiApiKey(config));
            openAiChatModel = OpenAiChatModel.builder()
                    .options(optionsBuilder.build())
                    .observationRegistry(observationRegistry)
                    .build();
        }

        ChatClient chatClient = TauClientConfig.buildChatClient(
                openAiChatModel,
                agentsMdSystemAdvisor,
                toolCallbacks,
                sandbox,
                observationRegistry);
        return new CachedOpenAiEndpoint(openAiChatModel, chatClient);
    }

    private ClientOptions buildOAuthClientOptions(ModelConfig config, OAuthTokenProvider tokenProvider) {
        Duration timeout = config.resolvedTimeout();
        SpringAiOpenAiHttpClient httpClient = SpringAiOpenAiHttpClient.builder()
                .observationRegistry(observationRegistry)
                .timeout(timeout)
                .build();
        ClientOptions.Builder builder = ClientOptions.builder()
                .httpClient(httpClient)
                .baseUrl(config.resolvedBaseUrl())
                .timeout(timeout)
                .maxRetries(DEFAULT_MAX_RETRIES)
                .putHeader("User-Agent", "spring-ai-openai")
                .credential(BearerTokenCredential.create(tokenProvider::getAccessToken));
        if (config.organizationId() != null && !config.organizationId().isBlank()) {
            builder.organization(config.organizationId().trim());
        }
        if (!config.headers().isEmpty()) {
            config.headers().forEach(builder::putHeader);
        }
        return builder.build();
    }

    private OAuthTokenProvider tokenProviderFor(OAuthClientConfig auth) {
        return oauthTokenProviders.computeIfAbsent(auth, cfg -> new OAuthTokenProvider(cfg, jsonMapper));
    }

    private Supplier<String> bearerTokenSupplierFor(GatewayConfig gateway) {
        if (gateway.auth() != null && gateway.auth().hasAnyField()) {
            if (!gateway.auth().isConfigured()) {
                return () -> {
                    throw new IllegalStateException("Incomplete OAuth configuration (missing: "
                            + gateway.auth().missingFieldsSummary()
                            + ").");
                };
            }
            OAuthTokenProvider provider = tokenProviderFor(gateway.auth());
            return provider::getAccessToken;
        }
        if (gateway.apiKey() != null && !gateway.apiKey().isBlank()) {
            String key = gateway.apiKey().trim();
            return () -> key;
        }
        return () -> null;
    }

    private ModelConfig resolveEffectiveExplicitConfig(String profileName, ModelConfig explicit) {
        if (explicit.gateway() == null) {
            return explicit;
        }
        GatewayConfig gateway = properties.gateways().get(explicit.gateway());
        if (gateway == null) {
            return explicit;
        }
        return gateway.toModelConfig(explicit.gateway(), explicit.resolvedModelId(profileName), explicit);
    }

    private DiscoveredModel findDiscoveredModel(String key) {
        if (properties.gateways().isEmpty()) {
            return null;
        }
        GatewayCatalog catalog = ensureGatewayCatalog();
        DiscoveredModel exact = catalog.byExactId().get(key);
        if (exact != null) {
            return exact;
        }
        return catalog.byLowercaseId().get(key.toLowerCase(Locale.ROOT));
    }

    private GatewayCatalog ensureGatewayCatalog() {
        if (properties.gateways().isEmpty()) {
            return GatewayCatalog.EMPTY;
        }
        GatewayCatalog current = gatewayCatalog;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            current = gatewayCatalog;
            if (current == null) {
                current = buildGatewayCatalog();
                gatewayCatalog = current;
            }
            return current;
        }
    }

    private GatewayCatalog buildGatewayCatalog() {
        if (properties.gateways().isEmpty()) {
            return GatewayCatalog.EMPTY;
        }
        List<DiscoveryResult> results = new ArrayList<>(properties.gateways().size());
        Map<String, DiscoveredModel> byExactId = new LinkedHashMap<>();
        Map<String, DiscoveredModel> byLowercaseId = new LinkedHashMap<>();
        Map<String, ExcludedGatewayModel> excludedByLowercaseId = new LinkedHashMap<>();

        for (Map.Entry<String, GatewayConfig> entry : properties.gateways().entrySet()) {
            String gatewayName = entry.getKey();
            GatewayConfig gateway = entry.getValue();
            DiscoveryResult result =
                    gatewayModelDiscovery.discover(gatewayName, gateway, bearerTokenSupplierFor(gateway));
            results.add(result);

            for (DiscoveredModel model : result.included()) {
                byExactId.putIfAbsent(model.id(), model);
                byLowercaseId.putIfAbsent(model.id().toLowerCase(Locale.ROOT), model);
            }
            for (Map.Entry<String, String> excluded : result.excludedReasons().entrySet()) {
                excludedByLowercaseId.putIfAbsent(
                        excluded.getKey().toLowerCase(Locale.ROOT),
                        new ExcludedGatewayModel(gatewayName, excluded.getKey(), excluded.getValue()));
            }
        }

        return new GatewayCatalog(
                List.copyOf(results),
                Collections.unmodifiableMap(byExactId),
                Collections.unmodifiableMap(byLowercaseId),
                Collections.unmodifiableMap(excludedByLowercaseId));
    }

    String resolveOpenAiApiKey(ModelConfig config) {
        if (config.apiKey() != null) {
            return config.apiKey().trim();
        }
        if (config.isDefaultOpenAiEndpoint()) {
            String envKey = envLookup.apply("OPENAI_API_KEY");
            return envKey != null ? envKey.trim() : "";
        }
        // Custom OpenAI-compatible endpoints (e.g. Ollama / LM Studio) default to no-auth when api-key is omitted.
        return "";
    }

    private String normalizeKey(String modelNameOrId) {
        if (modelNameOrId == null || modelNameOrId.isBlank()) {
            return properties.model();
        }
        return modelNameOrId.trim();
    }

    private static boolean isPresentKey(String value) {
        return value != null && !value.isBlank() && !"not-set".equals(value.trim());
    }
}
