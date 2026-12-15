package dev.tau.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for optional Model Context Protocol (MCP) servers whose tools are registered
 * alongside Tau's built-in tools. Servers are keyed by a logical name used for logging and for
 * prefixing exposed tool names (for example {@code filesystem_read_file}).
 *
 * <pre>
 * tau:
 *   mcp:
 *     servers:
 *       filesystem:
 *         command: npx
 *         args: ["-y", "@modelcontextprotocol/server-filesystem", "/tmp"]
 *       remote:
 *         url: http://localhost:8080/mcp
 * </pre>
 */
@ConfigurationProperties(prefix = "tau.mcp")
public class McpProperties {

    /** Master switch for MCP client support. */
    private boolean enabled = true;

    /** Configured MCP servers. */
    private Map<String, ServerSpec> servers = new LinkedHashMap<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Map<String, ServerSpec> getServers() {
        return servers;
    }

    public void setServers(Map<String, ServerSpec> servers) {
        this.servers = servers;
    }

    /** Connection details for a single MCP server. */
    public static class ServerSpec {

        /** Whether this server is registered. Defaults to true. */
        private boolean enabled = true;

        /** Stdio transport: command to launch (for example {@code npx} or {@code uvx}). */
        private String command;

        /** Stdio transport: command arguments. */
        private List<String> args = new ArrayList<>();

        /** Stdio transport: additional environment variables for the child process. */
        private Map<String, String> env = new LinkedHashMap<>();

        /** HTTP transports: server URL (streamable HTTP by default). */
        private String url;

        /**
         * Transport override: {@code stdio}, {@code streamable-http}, or {@code sse}.
         * Auto-detected when blank: {@code command} selects stdio, {@code url} selects
         * streamable HTTP.
         */
        private String transport;

        /** Per-request timeout applied to tool calls against this server. */
        private Duration requestTimeout = Duration.ofSeconds(60);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getCommand() {
            return command;
        }

        public void setCommand(String command) {
            this.command = command;
        }

        public List<String> getArgs() {
            return args;
        }

        public void setArgs(List<String> args) {
            this.args = args;
        }

        public Map<String, String> getEnv() {
            return env;
        }

        public void setEnv(Map<String, String> env) {
            this.env = env;
        }

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getTransport() {
            return transport;
        }

        public void setTransport(String transport) {
            this.transport = transport;
        }

        public Duration getRequestTimeout() {
            return requestTimeout;
        }

        public void setRequestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
        }
    }
}