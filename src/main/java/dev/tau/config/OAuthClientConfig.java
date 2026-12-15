package dev.tau.config;

import java.time.Duration;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * OAuth 2.0 {@code client_credentials} authentication settings for a model gateway or model profile.
 */
public record OAuthClientConfig(
        String tokenUrl,
        String clientId,
        String clientSecret,
        String scope,
        Integer refreshBufferSeconds) {

    public static final Duration DEFAULT_REFRESH_BUFFER = Duration.ofSeconds(60);

    @ConstructorBinding
    public OAuthClientConfig {
        tokenUrl = trimToNull(tokenUrl);
        clientId = trimToNull(clientId);
        clientSecret = trimToNull(clientSecret);
        scope = trimToNull(scope);
    }

    public OAuthClientConfig(String tokenUrl, String clientId, String clientSecret, String scope) {
        this(tokenUrl, clientId, clientSecret, scope, null);
    }

    /**
     * Returns {@code true} when all required OAuth client-credentials fields are populated.
     */
    public boolean isConfigured() {
        return isPresentValue(tokenUrl) && isPresentValue(clientId) && isPresentValue(clientSecret);
    }

    /**
     * Returns {@code true} when at least one OAuth field was declared in configuration.
     */
    public boolean hasAnyField() {
        return tokenUrl != null || clientId != null || clientSecret != null || scope != null;
    }

    /**
     * Returns a human-readable list of missing required fields, or {@code null} when fully configured.
     */
    public String missingFieldsSummary() {
        if (isConfigured()) {
            return null;
        }
        StringBuilder missing = new StringBuilder();
        if (!isPresentValue(tokenUrl)) {
            missing.append("token-url");
        }
        if (!isPresentValue(clientId)) {
            if (!missing.isEmpty()) {
                missing.append(", ");
            }
            missing.append("client-id");
        }
        if (!isPresentValue(clientSecret)) {
            if (!missing.isEmpty()) {
                missing.append(", ");
            }
            missing.append("client-secret");
        }
        return missing.toString();
    }

    /**
     * Returns how early before token expiration a cached token should be refreshed.
     */
    public Duration resolvedRefreshBuffer() {
        if (refreshBufferSeconds != null && refreshBufferSeconds > 0) {
            return Duration.ofSeconds(refreshBufferSeconds);
        }
        return DEFAULT_REFRESH_BUFFER;
    }

    static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean isPresentValue(String value) {
        return value != null && !value.isBlank() && !"not-set".equals(value);
    }
}
