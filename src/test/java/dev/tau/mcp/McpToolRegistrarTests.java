package dev.tau.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import dev.tau.config.McpProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class McpToolRegistrarTests {

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void noServersYieldsNoCallbacks() {
        McpProperties properties = new McpProperties();
        McpToolRegistrar registrar = new McpToolRegistrar(properties, mapper);
        assertThat(registrar.registerAll()).isEmpty();
        assertThatCode(registrar::close).doesNotThrowAnyException();
    }

    @Test
    void disabledRegistrarYieldsNoCallbacks() {
        McpProperties properties = new McpProperties();
        properties.setEnabled(false);
        properties.getServers().put("broken", failingServer());
        McpToolRegistrar registrar = new McpToolRegistrar(properties, mapper);
        assertThat(registrar.registerAll()).isEmpty();
    }

    @Test
    void serverWithIndividualDisabledFlagIsSkipped() {
        McpProperties properties = new McpProperties();
        McpProperties.ServerSpec spec = failingServer();
        spec.setEnabled(false);
        properties.getServers().put("broken", spec);
        McpToolRegistrar registrar = new McpToolRegistrar(properties, mapper);
        assertThat(registrar.registerAll()).isEmpty();
    }

    @Test
    void unreachableServerDegradesToEmptyInsteadOfThrowing() {
        McpProperties properties = new McpProperties();
        // "false" exists on every POSIX system and exits immediately without speaking MCP,
        // so the initialize handshake fails quickly.
        McpProperties.ServerSpec spec = new McpProperties.ServerSpec();
        spec.setCommand("false");
        properties.getServers().put("deadbeat", spec);

        McpToolRegistrar registrar = new McpToolRegistrar(properties, mapper);
        assertThat(registrar.registerAll()).isEmpty();
        assertThatCode(registrar::close).doesNotThrowAnyException();
    }

    @Test
    void stdioServerWithoutCommandFailsGracefully() {
        McpProperties properties = new McpProperties();
        properties.getServers().put("nameless", new McpProperties.ServerSpec());
        McpToolRegistrar registrar = new McpToolRegistrar(properties, mapper);
        assertThat(registrar.registerAll()).isEmpty();
    }

    @Test
    void httpServerWithoutUrlFailsGracefully() {
        McpProperties properties = new McpProperties();
        McpProperties.ServerSpec spec = new McpProperties.ServerSpec();
        spec.setTransport("streamable-http");
        properties.getServers().put("url-less", spec);
        McpToolRegistrar registrar = new McpToolRegistrar(properties, mapper);
        assertThat(registrar.registerAll()).isEmpty();
    }

    @Test
    void unknownTransportFailsGracefully() {
        McpProperties properties = new McpProperties();
        McpProperties.ServerSpec spec = new McpProperties.ServerSpec();
        spec.setTransport("carrier-pigeon");
        spec.setCommand("false");
        properties.getServers().put("weird", spec);
        McpToolRegistrar registrar = new McpToolRegistrar(properties, mapper);
        assertThat(registrar.registerAll()).isEmpty();
    }

    private static McpProperties.ServerSpec failingServer() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HOME", "/nonexistent");
        McpProperties.ServerSpec spec = new McpProperties.ServerSpec();
        spec.setCommand("this-command-does-not-exist-42");
        spec.setEnv(env);
        return spec;
    }
}