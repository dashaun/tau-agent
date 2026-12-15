package dev.tau.config;

import dev.tau.mcp.McpToolRegistrar;
import dev.tau.session.FileSessionRepository;
import dev.tau.tools.BashOutputSink;
import dev.tau.tools.CodingTools;
import dev.tau.tools.GitTools;
import dev.tau.tools.WorkspaceSandbox;
import io.micrometer.observation.ObservationRegistry;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.ai.autoconfigure.agents.advisor.AgentsMdSystemAdvisor;
import org.springframework.ai.autoconfigure.agents.advisor.AgentsMdTargetPathResolver;
import org.springframework.ai.autoconfigure.agents.advisor.DefaultAgentsMdTargetPathResolver;
import org.springframework.ai.autoconfigure.agents.config.AgentsMdProperties;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolver;
import org.springframework.ai.autoconfigure.agents.discovery.FilesystemAgentsMdResolver;
import org.springframework.ai.autoconfigure.agents.parser.AgentsMdReader;
import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ResourceLoader;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires Tau's {@link ChatClient}, {@link AgentsMdSystemAdvisor}, Spring AI 2.1 {@link SessionService},
 * and sandboxed {@link CodingTools}.
 */
@Configuration
@EnableConfigurationProperties({TauProperties.class, McpProperties.class})
public class TauClientConfig {

    @Bean
    WorkspaceSandbox workspaceSandbox(TauProperties properties) {
        return new WorkspaceSandbox(
                properties.resolvedWorkspacePath(),
                properties.resolvedAllowedRootPaths());
    }

    @Bean
    AgentsMdResolver agentsMdResolver(
            AgentsMdReader reader,
            AgentsMdProperties agentsMdProperties,
            ResourceLoader resourceLoader,
            WorkspaceSandbox sandbox,
            @Value("${tau.config-dir:${user.home}/.tau}") String configDir) {
        FilesystemAgentsMdResolver workspaceResolver = new FilesystemAgentsMdResolver(
                reader,
                resourceLoader,
                agentsMdProperties.location(),
                agentsMdProperties.fallbackLocation(),
                sandbox.root(),
                agentsMdProperties.maxDepth(),
                agentsMdProperties.maxDocuments(),
                agentsMdProperties.maxDocumentSize().toBytes(),
                agentsMdProperties.maxTotalSize().toBytes());
        workspaceResolver.setCacheTtl(agentsMdProperties.cacheTtl());
        if (agentsMdProperties.boundary() != null && !agentsMdProperties.boundary().isBlank()) {
            workspaceResolver.setBoundary(Path.of(agentsMdProperties.boundary()));
        }
        return new ConfigDirAgentsMdResolver(
                workspaceResolver,
                reader,
                Path.of(configDir),
                sandbox.root(),
                agentsMdProperties.location() != null,
                agentsMdProperties.fallbackLocation(),
                agentsMdProperties.maxDocuments(),
                agentsMdProperties.maxDocumentSize().toBytes(),
                agentsMdProperties.maxTotalSize().toBytes());
    }

    @Bean
    AgentsMdTargetPathResolver agentsMdTargetPathResolver(WorkspaceSandbox sandbox) {
        return new DefaultAgentsMdTargetPathResolver(sandbox.root());
    }

    @Bean
    BashOutputSink bashOutputSink() {
        return new BashOutputSink();
    }

    @Bean
    CodingTools codingTools(WorkspaceSandbox sandbox, TauProperties properties, BashOutputSink bashOutputSink) {
        return new CodingTools(sandbox, properties, bashOutputSink);
    }

    @Bean
    GitTools gitTools(WorkspaceSandbox sandbox, TauProperties properties) {
        return new GitTools(sandbox, properties);
    }

    @Bean(destroyMethod = "close")
    McpToolRegistrar mcpToolRegistrar(McpProperties mcpProperties, JsonMapper jsonMapper) {
        return new McpToolRegistrar(mcpProperties, jsonMapper);
    }

    /** Connects configured MCP servers once and exposes their tools as prefixed callbacks. */
    @Bean
    List<ToolCallback> mcpToolCallbacks(McpToolRegistrar mcpToolRegistrar) {
        return mcpToolRegistrar.registerAll();
    }

    /**
     * Primary so Spring AI auto-configurations that inject an unqualified
     * {@code List<ToolCallback>} resolve to the merged list instead of failing between
     * {@code codingToolCallbacks} and {@code mcpToolCallbacks}. Consumers that add the
     * built-ins themselves must explicitly select the MCP-only list.
     */
    @Bean
    @Primary
    List<ToolCallback> codingToolCallbacks(
            CodingTools codingTools,
            GitTools gitTools,
            @Qualifier("mcpToolCallbacks") List<ToolCallback> mcpToolCallbacks) {
        List<ToolCallback> callbacks = new ArrayList<>();
        callbacks.addAll(List.of(ToolCallbacks.from(codingTools)));
        callbacks.addAll(List.of(ToolCallbacks.from(gitTools)));
        callbacks.addAll(mcpToolCallbacks);
        return List.copyOf(callbacks);
    }

    @Bean
    @ConditionalOnMissingBean
    SessionRepository sessionRepository(TauProperties properties, JsonMapper jsonMapper) {
        return new FileSessionRepository(properties.sessions().resolvedSessionsPath(), jsonMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    SessionService sessionService(SessionRepository sessionRepository) {
        return DefaultSessionService.builder()
                .sessionRepository(sessionRepository)
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    @Bean
    ChatClient tauChatClient(
            ChatModel chatModel,
            AgentsMdSystemAdvisor agentsMdSystemAdvisor,
            @Qualifier("codingToolCallbacks") List<ToolCallback> toolCallbacks,
            WorkspaceSandbox sandbox,
            ObjectProvider<ObservationRegistry> observationRegistryProvider) {

        ObservationRegistry registry =
                observationRegistryProvider.getIfUnique(() -> ObservationRegistry.NOOP);

        return buildChatClient(chatModel, agentsMdSystemAdvisor, toolCallbacks, sandbox, registry);
    }

    @Bean
    ModelClientRegistry modelClientRegistry(
            ChatClient tauChatClient,
            ChatModel chatModel,
            TauProperties properties,
            AgentsMdSystemAdvisor agentsMdSystemAdvisor,
            @Qualifier("codingToolCallbacks") List<ToolCallback> toolCallbacks,
            WorkspaceSandbox sandbox,
            ObjectProvider<ObservationRegistry> observationRegistryProvider,
            JsonMapper jsonMapper,
            @Value("${spring.ai.anthropic.api-key:}") String anthropicApiKey) {

        ObservationRegistry registry =
                observationRegistryProvider.getIfUnique(() -> ObservationRegistry.NOOP);

        return new ModelClientRegistry(
                tauChatClient,
                chatModel,
                properties,
                agentsMdSystemAdvisor,
                toolCallbacks,
                sandbox,
                registry,
                anthropicApiKey,
                System::getenv,
                jsonMapper,
                null);
    }

    static ChatClient buildChatClient(
            ChatModel chatModel,
            AgentsMdSystemAdvisor agentsMdSystemAdvisor,
            List<ToolCallback> toolCallbacks,
            WorkspaceSandbox sandbox,
            ObservationRegistry registry) {

        ChatClient.Builder builder = ChatClient.builder(chatModel, registry, null, null)
                .defaultSystem(buildSystemPrompt(sandbox))
                .defaultAdvisors(AdvisorParams.toolCallingAdvisorAutoRegister(false));

        if (agentsMdSystemAdvisor != null) {
            builder.defaultAdvisors(agentsMdSystemAdvisor);
        }
        if (toolCallbacks != null && !toolCallbacks.isEmpty()) {
            builder.defaultTools(toolCallbacks.toArray());
        }

        return builder.build();
    }

    static String buildSystemPrompt(WorkspaceSandbox sandbox) {
        String osName = System.getProperty("os.name", "unknown");
        String osArch = System.getProperty("os.arch", "unknown");
        String shell = osName.toLowerCase(Locale.ROOT).contains("win")
                ? "cmd /c"
                : System.getenv().getOrDefault("SHELL", "/bin/sh");

        List<Path> allowedRoots = sandbox.allowedRoots();
        String allowedRootsLine = allowedRoots.isEmpty()
                ? ""
                : "\n- Additional allowed roots: "
                        + allowedRoots.stream()
                                .map(Path::toString)
                                .collect(java.util.stream.Collectors.joining(", "));
        String confinementGuideline = allowedRoots.isEmpty()
                ? "All file and shell operations are confined to the current working directory."
                : "File tools (`readFile`, `writeFile`, `editFile`, `listFiles`, `searchText`) are confined to the current working directory and the additional allowed roots listed above; shell commands run in the current working directory.";

        return """
                You are Tau (`tau`), a concise, pragmatic terminal-based AI coding agent written in Java 25 and Spring AI.

                Environment:
                - Working directory: %s%s
                - OS: %s (%s)
                - Shell: %s

                Guidelines:
                - %s
                - Inspect files with `listFiles`, `searchText`, and `readFile` before proposing or applying edits.
                - Prefer `editFile` for targeted modifications to existing files and `writeFile` for creating new files.
                - Use `bash` to run builds, tests, or git commands when helpful.
                - If a user declines a mutating or shell tool call, respect the decision and adapt without assuming the action occurred.
                - Keep explanations crisp, accurate, and grounded in files you actually read.
                """
                .formatted(sandbox.root(), allowedRootsLine, osName, osArch, shell, confinementGuideline);
    }
}
