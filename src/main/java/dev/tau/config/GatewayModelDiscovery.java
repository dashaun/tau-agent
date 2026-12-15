package dev.tau.config;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Queries OpenAI-compatible {@code GET <base-url>/models} endpoints on configured gateways
 * and applies each gateway's owner/model inclusion and exclusion rules.
 */
public class GatewayModelDiscovery {

    private static final Duration DISCOVERY_TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;

    public record DiscoveredModel(String gatewayName, String id, String ownedBy, ModelConfig config) {}

    public record DiscoveryResult(
            String gatewayName,
            List<DiscoveredModel> included,
            Map<String, String> excludedReasons,
            String errorMessage) {
        public boolean hasError() {
            return errorMessage != null && !errorMessage.isBlank();
        }
    }

    public GatewayModelDiscovery(JsonMapper jsonMapper) {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), jsonMapper);
    }

    GatewayModelDiscovery(HttpClient httpClient, JsonMapper jsonMapper) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
    }

    public DiscoveryResult discover(
            String gatewayName, GatewayConfig gateway, Supplier<String> bearerTokenSupplier) {
        Objects.requireNonNull(gatewayName, "gatewayName");
        Objects.requireNonNull(gateway, "gateway");

        if (!gateway.isDiscoverModelsEnabled()) {
            return new DiscoveryResult(gatewayName, List.of(), Map.of(), null);
        }

        String modelsUrl = gateway.modelsEndpointUrl();
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(URI.create(modelsUrl))
                .timeout(DISCOVERY_TIMEOUT)
                .header("Accept", "application/json")
                .GET();

        gateway.headers().forEach(requestBuilder::header);

        try {
            String token = bearerTokenSupplier != null ? bearerTokenSupplier.get() : null;
            if (token != null && !token.isBlank()) {
                requestBuilder.header("Authorization", "Bearer " + token.trim());
            }
        } catch (RuntimeException ex) {
            return new DiscoveryResult(
                    gatewayName,
                    List.of(),
                    Map.of(),
                    "Authentication failed: " + ex.getMessage());
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new DiscoveryResult(gatewayName, List.of(), Map.of(), "Interrupted while querying " + modelsUrl);
        } catch (IOException ex) {
            return new DiscoveryResult(
                    gatewayName, List.of(), Map.of(), "Could not reach " + modelsUrl + ": " + ex.getMessage());
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return new DiscoveryResult(
                    gatewayName,
                    List.of(),
                    Map.of(),
                    modelsUrl + " returned HTTP " + response.statusCode());
        }

        try {
            return parseModelsResponse(gatewayName, gateway, response.body());
        } catch (RuntimeException ex) {
            return new DiscoveryResult(
                    gatewayName,
                    List.of(),
                    Map.of(),
                    "Failed to parse model list from " + modelsUrl + ": " + ex.getMessage());
        }
    }

    DiscoveryResult parseModelsResponse(String gatewayName, GatewayConfig gateway, String body) {
        JsonNode root = jsonMapper.readTree(body);
        JsonNode dataNode = root.path("data");
        if (!dataNode.isArray()) {
            return new DiscoveryResult(
                    gatewayName, List.of(), Map.of(), "Response from /models did not contain a data array.");
        }

        List<DiscoveredModel> included = new ArrayList<>();
        Map<String, String> excludedReasons = new LinkedHashMap<>();

        for (JsonNode entry : dataNode) {
            String id = entry.path("id").asString("").trim();
            if (id.isEmpty()) {
                continue;
            }
            String ownedBy = entry.path("owned_by").asString("").trim();
            Optional<String> exclusion = gateway.exclusionReason(id, ownedBy);
            if (exclusion.isPresent()) {
                excludedReasons.put(id, exclusion.get());
                continue;
            }
            ModelConfig modelConfig = gateway.toModelConfig(gatewayName, id, null);
            included.add(new DiscoveredModel(gatewayName, id, ownedBy, modelConfig));
        }

        included.sort(Comparator.comparing(DiscoveredModel::id, String.CASE_INSENSITIVE_ORDER));
        return new DiscoveryResult(gatewayName, List.copyOf(included), Map.copyOf(excludedReasons), null);
    }
}
