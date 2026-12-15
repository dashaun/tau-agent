package dev.tau.config;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration for a named model profile declared under {@code tau.models.<name>}
 * (typically in {@code ~/.tau/config.yml}).
 */
public record ModelConfig(
        Provider provider,
        String model,
        String baseUrl,
        String apiKey,
        Integer maxTokens,
        Integer maxCompletionTokens,
        String organizationId,
        Map<String, String> headers,
        Integer timeoutSeconds,
        Integer contextWindow,
        String gateway,
        OAuthClientConfig auth) {

    public static final String DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1";
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(10);
    public static final int DEFAULT_ANTHROPIC_CONTEXT_WINDOW = 200_000;
    public static final int DEFAULT_OPENAI_CONTEXT_WINDOW = 128_000;

    public enum Provider {
        OPENAI,
        ANTHROPIC
    }

    @ConstructorBinding
    public ModelConfig {
        if (provider == null) {
            provider = Provider.OPENAI;
        }
        if (headers == null || headers.isEmpty()) {
            headers = Map.of();
        } else {
            headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        }
        if (gateway != null) {
            String trimmed = gateway.trim();
            gateway = trimmed.isEmpty() ? null : trimmed;
        }
    }

    public ModelConfig(
            Provider provider,
            String model,
            String baseUrl,
            String apiKey,
            Integer maxTokens,
            Integer maxCompletionTokens,
            String organizationId,
            Map<String, String> headers) {
        this(
                provider,
                model,
                baseUrl,
                apiKey,
                maxTokens,
                maxCompletionTokens,
                organizationId,
                headers,
                null,
                null,
                null,
                null);
    }

    public ModelConfig(
            Provider provider,
            String model,
            String baseUrl,
            String apiKey,
            Integer maxTokens,
            Integer maxCompletionTokens,
            String organizationId,
            Map<String, String> headers,
            Integer timeoutSeconds) {
        this(
                provider,
                model,
                baseUrl,
                apiKey,
                maxTokens,
                maxCompletionTokens,
                organizationId,
                headers,
                timeoutSeconds,
                null,
                null,
                null);
    }

    public ModelConfig(
            Provider provider,
            String model,
            String baseUrl,
            String apiKey,
            Integer maxTokens,
            Integer maxCompletionTokens,
            String organizationId,
            Map<String, String> headers,
            Integer timeoutSeconds,
            Integer contextWindow) {
        this(
                provider,
                model,
                baseUrl,
                apiKey,
                maxTokens,
                maxCompletionTokens,
                organizationId,
                headers,
                timeoutSeconds,
                contextWindow,
                null,
                null);
    }

    /**
     * Resolves the model ID sent to the provider API, falling back to the profile name when omitted.
     */
    public String resolvedModelId(String profileName) {
        if (model != null && !model.isBlank()) {
            return model.trim();
        }
        return profileName;
    }

    /**
     * Resolves the base URL for OpenAI-compatible models, defaulting to {@value #DEFAULT_OPENAI_BASE_URL}.
     */
    public String resolvedBaseUrl() {
        if (provider != Provider.OPENAI) {
            return baseUrl != null && !baseUrl.isBlank() ? baseUrl.trim() : null;
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            return DEFAULT_OPENAI_BASE_URL;
        }
        return baseUrl.trim();
    }

    /**
     * Resolves the HTTP request/streaming timeout, defaulting to 10 minutes instead of Spring AI's 60-second default.
     */
    public Duration resolvedTimeout() {
        if (timeoutSeconds != null && timeoutSeconds > 0) {
            return Duration.ofSeconds(timeoutSeconds);
        }
        return DEFAULT_TIMEOUT;
    }

    /**
     * Resolves the model's context window size in tokens, using an explicit {@code context-window}
     * value if configured or falling back to well-known model family defaults.
     */
    public int resolvedContextWindow(String profileName) {
        if (contextWindow != null && contextWindow > 0) {
            return contextWindow;
        }
        return defaultContextWindow(provider, resolvedModelId(profileName));
    }

    /**
     * Infers a sensible default context window size in tokens for well-known model families.
     */
    public static int defaultContextWindow(Provider provider, String modelId) {
        String normalized = modelId == null ? "" : modelId.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("gemini") || normalized.contains("gpt-4.1")) {
            return 1_000_000;
        }
        if (normalized.contains("claude")) {
            return normalized.contains("1m") ? 1_000_000 : DEFAULT_ANTHROPIC_CONTEXT_WINDOW;
        }
        if (normalized.startsWith("gpt-5")) {
            return 400_000;
        }
        if (normalized.startsWith("o1") || normalized.startsWith("o3") || normalized.startsWith("o4")) {
            return 200_000;
        }
        if (provider == Provider.ANTHROPIC) {
            return DEFAULT_ANTHROPIC_CONTEXT_WINDOW;
        }
        return DEFAULT_OPENAI_CONTEXT_WINDOW;
    }

    /**
     * Returns {@code true} when this OpenAI model targets the default OpenAI cloud endpoint
     * ({@value #DEFAULT_OPENAI_BASE_URL}) rather than a custom OpenAI-compatible server.
     */
    public boolean isDefaultOpenAiEndpoint() {
        if (provider != Provider.OPENAI) {
            return false;
        }
        String resolved = resolvedBaseUrl();
        String normalized = resolved.endsWith("/") ? resolved.substring(0, resolved.length() - 1) : resolved;
        return DEFAULT_OPENAI_BASE_URL.equalsIgnoreCase(normalized);
    }
}
