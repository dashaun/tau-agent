package dev.tau.mcp;

import dev.tau.cli.TauCliOptions;
import dev.tau.config.McpProperties;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.json.JsonMapper;

/**
 * Connects configured MCP servers (best-effort) and exposes their tools as Spring AI
 * {@link ToolCallback}s with a {@code <server>_} name prefix so they cannot shadow Tau's
 * built-in tools. Connection failures degrade to warnings: Tau stays usable without the
 * affected server.
 */
public class McpToolRegistrar {

    private static final Logger logger = LoggerFactory.getLogger(McpToolRegistrar.class);

    private static final String TAU_CLIENT_NAME = "tau";

    private final McpProperties properties;
    private final JsonMapper objectMapper;
    private final List<McpSyncClient> clients = new ArrayList<>();

    public McpToolRegistrar(McpProperties properties, JsonMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /**
     * Connects every enabled server and returns the prefixed tool callbacks. Never throws:
     * per-server failures are logged and skipped.
     */
    public List<ToolCallback> registerAll() {
        if (!properties.isEnabled() || properties.getServers().isEmpty()) {
            return List.of();
        }
        McpJsonMapper jsonMapper = new JacksonMcpJsonMapper(objectMapper);
        List<ToolCallback> callbacks = new ArrayList<>();
        properties.getServers().forEach((name, spec) -> {
            if (name == null || name.isBlank() || spec == null || !spec.isEnabled()) {
                return;
            }
            try {
                McpSyncClient client = connect(name, spec, jsonMapper);
                clients.add(client);
                ToolCallback[] serverCallbacks = SyncMcpToolCallbackProvider.builder()
                        .addMcpClient(client)
                        .toolNamePrefixGenerator(
                                (connectionInfo, tool) -> toolPrefix(name) + "_" + tool.name())
                        .build()
                        .getToolCallbacks();
                callbacks.addAll(List.of(serverCallbacks));
                logger.info("MCP server '{}' connected; {} tool(s) registered", name, serverCallbacks.length);
            } catch (Exception ex) {
                logger.warn(
                        "MCP server '{}' failed to connect; continuing without it: {}",
                        name,
                        ex.getMessage());
            }
        });
        return List.copyOf(callbacks);
    }

    /** Closes all connected MCP clients; safe to call more than once. */
    public void close() {
        List<McpSyncClient> toClose = List.copyOf(clients);
        clients.clear();
        for (McpSyncClient client : toClose) {
            try {
                client.closeGracefully();
            } catch (Exception ex) {
                try {
                    client.close();
                } catch (Exception ignored) {
                    // best-effort shutdown
                }
            }
        }
    }

    private McpSyncClient connect(String name, McpProperties.ServerSpec spec, McpJsonMapper jsonMapper) {
        String transport = resolvedTransport(spec);
        McpClientTransport clientTransport = switch (transport) {
            case "stdio" -> new StdioClientTransport(stdioParameters(spec), jsonMapper);
            case "sse" -> sseTransport(name, spec, jsonMapper);
            case "streamable-http" -> streamableHttpTransport(name, spec, jsonMapper);
            default -> throw new IllegalArgumentException(
                    "unknown MCP transport '" + transport + "' for server '" + name
                            + "' (expected stdio, streamable-http, or sse)");
        };
        McpSyncClient client = McpClient.sync(clientTransport)
                .clientInfo(McpSchema.Implementation.builder(TAU_CLIENT_NAME, TauCliOptions.version()).build())
                .requestTimeout(spec.getRequestTimeout())
                .build();
        client.initialize();
        return client;
    }

    // Retained for opt-in compatibility with legacy HTTP+SSE MCP servers.
    @SuppressWarnings("deprecation")
    private McpClientTransport sseTransport(String name, McpProperties.ServerSpec spec, McpJsonMapper jsonMapper) {
        String url = requireUrl(name, spec);
        return HttpClientSseClientTransport.builder(url).jsonMapper(jsonMapper).build();
    }

    private McpClientTransport streamableHttpTransport(
            String name, McpProperties.ServerSpec spec, McpJsonMapper jsonMapper) {
        String url = requireUrl(name, spec);
        return HttpClientStreamableHttpTransport.builder(url).jsonMapper(jsonMapper).build();
    }

    private ServerParameters stdioParameters(McpProperties.ServerSpec spec) {
        String command = spec.getCommand();
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("stdio MCP server requires a 'command'");
        }
        ServerParameters.Builder builder = ServerParameters.builder(command);
        if (spec.getArgs() != null && !spec.getArgs().isEmpty()) {
            builder.args(spec.getArgs());
        }
        if (spec.getEnv() != null && !spec.getEnv().isEmpty()) {
            builder.env(spec.getEnv());
        }
        return builder.build();
    }

    private String requireUrl(String name, McpProperties.ServerSpec spec) {
        String url = spec.getUrl();
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("HTTP MCP server '" + name + "' requires a 'url'");
        }
        return url;
    }

    private String resolvedTransport(McpProperties.ServerSpec spec) {
        String explicit = spec.getTransport();
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim().toLowerCase(Locale.ROOT);
        }
        if (spec.getCommand() != null && !spec.getCommand().isBlank()) {
            return "stdio";
        }
        return "streamable-http";
    }

    private static String toolPrefix(String serverName) {
        StringBuilder prefix = new StringBuilder(serverName.length());
        for (char c : serverName.toLowerCase(Locale.ROOT).toCharArray()) {
            prefix.append(Character.isLetterOrDigit(c) ? c : '_');
        }
        return prefix.toString();
    }
}