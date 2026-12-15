package dev.tau.config;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Fetches, caches, and transparently refreshes OAuth 2.0 {@code client_credentials} Bearer tokens.
 */
public class OAuthTokenProvider {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final long DEFAULT_EXPIRES_IN_SECONDS = 300L;

    private final OAuthClientConfig config;
    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    private volatile CachedToken cachedToken;

    private record CachedToken(String accessToken, Instant expiresAt) {}

    public OAuthTokenProvider(OAuthClientConfig config, JsonMapper jsonMapper) {
        this(
                config,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
                jsonMapper,
                Clock.systemUTC());
    }

    OAuthTokenProvider(OAuthClientConfig config, HttpClient httpClient, JsonMapper jsonMapper, Clock clock) {
        this.config = Objects.requireNonNull(config, "config");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Returns a valid Bearer access token, fetching or refreshing it if needed.
     */
    public String getAccessToken() {
        Instant now = clock.instant();
        CachedToken current = cachedToken;
        if (isValid(current, now)) {
            return current.accessToken();
        }
        synchronized (this) {
            now = clock.instant();
            current = cachedToken;
            if (isValid(current, now)) {
                return current.accessToken();
            }
            CachedToken refreshed = fetchToken(now);
            cachedToken = refreshed;
            return refreshed.accessToken();
        }
    }

    /**
     * Clears any cached access token so the next call fetches a fresh token.
     */
    public void invalidate() {
        cachedToken = null;
    }

    private boolean isValid(CachedToken token, Instant now) {
        if (token == null) {
            return false;
        }
        return now.plus(config.resolvedRefreshBuffer()).isBefore(token.expiresAt());
    }

    private CachedToken fetchToken(Instant requestedAt) {
        if (!config.isConfigured()) {
            throw new IllegalStateException(
                    "OAuth client credentials are incomplete (missing: " + config.missingFieldsSummary() + ").");
        }
        String basicCredentials = Base64.getEncoder()
                .encodeToString((config.clientId() + ":" + config.clientSecret()).getBytes(StandardCharsets.UTF_8));
        StringBuilder formBody = new StringBuilder("grant_type=client_credentials");
        if (config.scope() != null && !config.scope().isBlank()) {
            formBody.append("&scope=").append(URLEncoder.encode(config.scope(), StandardCharsets.UTF_8));
        }

        HttpRequest request = HttpRequest.newBuilder(URI.create(config.tokenUrl()))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Basic " + basicCredentials)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(formBody.toString(), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted while requesting OAuth token from " + config.tokenUrl(), ex);
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "Failed to request OAuth token from " + config.tokenUrl() + ": " + ex.getMessage(), ex);
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException(
                    "OAuth token endpoint " + config.tokenUrl() + " returned HTTP " + response.statusCode()
                            + summarizeBody(response.body()));
        }

        JsonNode root = jsonMapper.readTree(response.body());
        String accessToken = root.path("access_token").asString("");
        if (accessToken.isBlank()) {
            throw new IllegalStateException(
                    "OAuth token endpoint " + config.tokenUrl() + " response did not include access_token.");
        }
        long expiresIn = root.path("expires_in").asLong(DEFAULT_EXPIRES_IN_SECONDS);
        if (expiresIn <= 0) {
            expiresIn = DEFAULT_EXPIRES_IN_SECONDS;
        }
        return new CachedToken(accessToken.trim(), requestedAt.plusSeconds(expiresIn));
    }

    private static String summarizeBody(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String singleLine = body.replaceAll("\\s+", " ").trim();
        if (singleLine.length() > 200) {
            singleLine = singleLine.substring(0, 200) + "...";
        }
        return ": " + singleLine;
    }
}
