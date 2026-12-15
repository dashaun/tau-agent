package dev.tau.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration for an OpenAI-compatible model gateway declared under {@code tau.gateways.<name>}
 * (typically in {@code ~/.tau/config.yml}), supporting automatic {@code /v1/models} discovery,
 * owner/model allowlists and denylists, and static or OAuth2 client-credentials authentication.
 */
public record GatewayConfig(
        String baseUrl,
        String apiKey,
        OAuthClientConfig auth,
        Boolean discoverModels,
        List<String> includeOwners,
        List<String> excludeOwners,
        List<String> includeModels,
        List<String> excludeModels,
        Integer maxTokens,
        Integer maxCompletionTokens,
        String organizationId,
        Map<String, String> headers,
        Integer timeoutSeconds,
        Map<String, ModelConfig> models) {

    @ConstructorBinding
    public GatewayConfig {
        baseUrl = OAuthClientConfig.trimToNull(baseUrl);
        apiKey = apiKey != null ? apiKey.trim() : null;
        includeOwners = sanitizeList(includeOwners);
        excludeOwners = sanitizeList(excludeOwners);
        includeModels = sanitizeList(includeModels);
        excludeModels = sanitizeList(excludeModels);
        if (headers == null || headers.isEmpty()) {
            headers = Map.of();
        } else {
            headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        }
        if (models == null || models.isEmpty()) {
            models = Map.of();
        } else {
            models = Collections.unmodifiableMap(new LinkedHashMap<>(models));
        }
    }

    public GatewayConfig(
            String baseUrl,
            String apiKey,
            OAuthClientConfig auth,
            List<String> excludeOwners,
            List<String> excludeModels) {
        this(
                baseUrl,
                apiKey,
                auth,
                Boolean.TRUE,
                List.of(),
                excludeOwners,
                List.of(),
                excludeModels,
                null,
                null,
                null,
                Map.of(),
                null,
                Map.of());
    }

    public String resolvedBaseUrl() {
        return baseUrl != null ? baseUrl : ModelConfig.DEFAULT_OPENAI_BASE_URL;
    }

    public String modelsEndpointUrl() {
        String resolved = resolvedBaseUrl();
        String normalized = resolved.endsWith("/") ? resolved.substring(0, resolved.length() - 1) : resolved;
        return normalized + "/models";
    }

    public boolean isDiscoverModelsEnabled() {
        return discoverModels == null || discoverModels;
    }

    public Duration resolvedTimeout() {
        if (timeoutSeconds != null && timeoutSeconds > 0) {
            return Duration.ofSeconds(timeoutSeconds);
        }
        return ModelConfig.DEFAULT_TIMEOUT;
    }

    /**
     * Evaluates this gateway's owner and model inclusion/exclusion rules.
     *
     * @return an exclusion reason when the model must be excluded, or empty when allowed
     */
    public Optional<String> exclusionReason(String modelId, String ownedBy) {
        String normalizedModel = modelId == null ? "" : modelId.trim();
        String normalizedOwner = ownedBy == null ? "" : ownedBy.trim();

        for (String excludedOwner : excludeOwners) {
            if (!normalizedOwner.isEmpty() && matchesPattern(normalizedOwner, excludedOwner)) {
                return Optional.of("owner '" + normalizedOwner + "' is excluded");
            }
        }
        if (!includeOwners.isEmpty()) {
            boolean ownerAllowed = !normalizedOwner.isEmpty()
                    && includeOwners.stream().anyMatch(pattern -> matchesPattern(normalizedOwner, pattern));
            if (!ownerAllowed) {
                String label = normalizedOwner.isEmpty() ? "<unknown>" : normalizedOwner;
                return Optional.of("owner '" + label + "' is not in include-owners");
            }
        }
        return modelIdExclusionReason(normalizedModel);
    }

    /**
     * Evaluates model-ID-only rules ({@code exclude-models} and {@code include-models}) when
     * {@code owned_by} metadata is not available.
     */
    public Optional<String> modelIdExclusionReason(String modelId) {
        String normalizedModel = modelId == null ? "" : modelId.trim();
        for (String excludedModel : excludeModels) {
            if (matchesPattern(normalizedModel, excludedModel)) {
                return Optional.of("matches exclude-models pattern '" + excludedModel + "'");
            }
        }
        if (!includeModels.isEmpty()) {
            boolean allowed = includeModels.stream().anyMatch(pattern -> matchesPattern(normalizedModel, pattern));
            if (!allowed) {
                return Optional.of("not in include-models");
            }
        }
        return Optional.empty();
    }

    /**
     * Looks up per-model overrides declared under {@code tau.gateways.<name>.models}.
     */
    public ModelConfig findModelOverride(String modelId) {
        if (modelId == null || models.isEmpty()) {
            return null;
        }
        ModelConfig exact = models.get(modelId);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, ModelConfig> entry : models.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(modelId)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * Builds an effective {@link ModelConfig} for a model routed through this gateway, merging
     * gateway defaults with any per-model override.
     */
    public ModelConfig toModelConfig(String gatewayName, String modelId, ModelConfig override) {
        ModelConfig effectiveOverride = override != null ? override : findModelOverride(modelId);
        String resolvedModel = effectiveOverride != null && effectiveOverride.model() != null && !effectiveOverride.model().isBlank()
                ? effectiveOverride.model().trim()
                : modelId;
        String resolvedUrl = effectiveOverride != null && effectiveOverride.baseUrl() != null && !effectiveOverride.baseUrl().isBlank()
                ? effectiveOverride.baseUrl().trim()
                : resolvedBaseUrl();
        String resolvedApiKey = effectiveOverride != null && effectiveOverride.apiKey() != null
                ? effectiveOverride.apiKey()
                : apiKey;
        OAuthClientConfig resolvedAuth = effectiveOverride != null && effectiveOverride.auth() != null
                ? effectiveOverride.auth()
                : auth;
        Integer resolvedMaxTokens = effectiveOverride != null && effectiveOverride.maxTokens() != null
                ? effectiveOverride.maxTokens()
                : maxTokens;
        Integer resolvedMaxCompletionTokens = effectiveOverride != null && effectiveOverride.maxCompletionTokens() != null
                ? effectiveOverride.maxCompletionTokens()
                : maxCompletionTokens;
        String resolvedOrgId = effectiveOverride != null && effectiveOverride.organizationId() != null
                ? effectiveOverride.organizationId()
                : organizationId;
        Integer resolvedTimeout = effectiveOverride != null && effectiveOverride.timeoutSeconds() != null
                ? effectiveOverride.timeoutSeconds()
                : timeoutSeconds;
        Integer resolvedContextWindow = effectiveOverride != null ? effectiveOverride.contextWindow() : null;

        Map<String, String> mergedHeaders = new LinkedHashMap<>(headers);
        if (effectiveOverride != null && !effectiveOverride.headers().isEmpty()) {
            mergedHeaders.putAll(effectiveOverride.headers());
        }

        return new ModelConfig(
                ModelConfig.Provider.OPENAI,
                resolvedModel,
                resolvedUrl,
                resolvedApiKey,
                resolvedMaxTokens,
                resolvedMaxCompletionTokens,
                resolvedOrgId,
                mergedHeaders,
                resolvedTimeout,
                resolvedContextWindow,
                gatewayName,
                resolvedAuth);
    }

    static boolean matchesPattern(String value, String pattern) {
        if (value == null || pattern == null) {
            return false;
        }
        String normalizedValue = value.trim().toLowerCase(Locale.ROOT);
        String normalizedPattern = pattern.trim().toLowerCase(Locale.ROOT);
        if (!normalizedPattern.contains("*")) {
            return normalizedValue.equals(normalizedPattern);
        }
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < normalizedPattern.length(); i++) {
            char c = normalizedPattern.charAt(i);
            if (c == '*') {
                regex.append(".*");
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString()).matcher(normalizedValue).matches();
    }

    private static List<String> sanitizeList(List<String> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        List<String> cleaned = new ArrayList<>(input.size());
        for (String item : input) {
            if (item != null && !item.isBlank()) {
                cleaned.add(item.trim());
            }
        }
        return List.copyOf(cleaned);
    }
}
