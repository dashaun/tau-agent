package dev.tau;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import dev.tau.agent.AgentLoopService;
import dev.tau.config.ConfigDirAgentsMdResolver;
import dev.tau.config.GatewayConfig;
import dev.tau.config.ModelClientRegistry;
import dev.tau.config.ModelClientRegistry.ModelDescriptor;
import dev.tau.config.ModelConfig;
import dev.tau.config.ModelConfig.Provider;
import dev.tau.config.OAuthClientConfig;
import dev.tau.config.TauProperties;
import dev.tau.session.FileSessionRepository;
import dev.tau.tools.CodingTools;
import dev.tau.tools.GitTools;
import dev.tau.tools.WorkspaceSandbox;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.ai.autoconfigure.agents.advisor.AgentsMdSystemAdvisor;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolution;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResolver;
import org.springframework.ai.autoconfigure.agents.discovery.AgentsMdResource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class TauApplicationTests {

    @Test
    void contextLoadsWithAllCoreBeansAndDefaults() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(TauApplication.class)
                .properties(
                        "tau.cli.enabled=false",
                        "spring.config.import=optional:file:${java.io.tmpdir}/tau-nonexistent-test-config.yml")
                .run()) {

            assertThat(context.getBean(ChatClient.class)).isNotNull();
            assertThat(context.getBean(ModelClientRegistry.class)).isNotNull();
            assertThat(context.getBean(AgentsMdSystemAdvisor.class)).isNotNull();
            assertThat(context.getBean(AgentsMdResolver.class)).isInstanceOf(ConfigDirAgentsMdResolver.class);
            assertThat(context.getBean(SessionRepository.class)).isInstanceOf(FileSessionRepository.class);
            assertThat(context.getBean(SessionService.class)).isNotNull();
            assertThat(context.getBean(AgentLoopService.class)).isNotNull();
            assertThat(context.getBean(CodingTools.class)).isNotNull();
            assertThat(context.getBean(GitTools.class)).isNotNull();

            TauProperties properties = context.getBean(TauProperties.class);
            assertThat(properties.maxTurns()).isZero();
            assertThat(properties.sessions().compaction().isEnabled()).isTrue();
            assertThat(properties.sessions().compaction().contextThresholdPercent()).isEqualTo(70);
            assertThat(properties.sessions().compaction().maxTurns()).isZero();
            assertThat(properties.sessions().compaction().keepLastTurns()).isEqualTo(6);

            @SuppressWarnings("unchecked")
            List<ToolCallback> callbacks = (List<ToolCallback>) context.getBean("codingToolCallbacks");
            assertThat(callbacks)
                    .extracting(cb -> cb.getToolDefinition().name())
                    .containsExactlyInAnyOrder(
                            "readFile", "writeFile", "editFile", "listFiles", "searchText", "bash",
                            "gitStatus", "gitDiff");
        }
    }

    @Test
    void autoImportsUserConfigYamlAndGlobalAgentsMdFromUserHome(@TempDir Path tempDir) throws IOException {
        Path tauDir = Files.createDirectories(tempDir.resolve(".tau"));
        Path workspace = Files.createDirectories(tempDir.resolve("project"));
        Files.createDirectories(workspace.resolve(".git"));

        Files.writeString(tauDir.resolve("AGENTS.md"), "# Global Tau Rules\nUse clean Java.");
        Files.writeString(workspace.resolve("AGENTS.md"), "# Project Tau Rules\nKeep tests fast.");
        Files.writeString(
                tauDir.resolve("config.yml"),
                """
                tau:
                  model: ollama-qwen
                  allowed-roots:
                    - ~/Documents/Shared Notes
                  sessions:
                    dir: ~/custom-sessions
                    compaction:
                      enabled: true
                      max-turns: 12
                      keep-last-turns: 4
                      max-tokens: 50000
                      overlap-size: 3
                      model: claude-opus
                  gateways:
                    local-gateway:
                      base-url: https://gateway.example.test/v1
                      discover-models: false
                      exclude-owners:
                        - internal-bot
                      exclude-models:
                        - blocked-*
                      auth:
                        token-url: https://auth.example.test/oauth2/token
                        client-id: tau
                        client-secret: test-secret
                        scope: models.invoke
                      models:
                        "[deepseek-ai/DeepSeek-V4]":
                          context-window: 1048576
                  models:
                    gpt-4o:
                      api-key: sk-test-openai
                      max-completion-tokens: 4096
                    gw-deepseek:
                      gateway: local-gateway
                      model: deepseek-ai/DeepSeek-V4
                      context-window: 1048576
                    ollama-qwen:
                      base-url: http://localhost:11434/v1
                      model: qwen2.5-coder:32b
                      max-tokens: 2048
                      timeout-seconds: 900
                    openrouter-r1:
                      base-url: https://openrouter.ai/api/v1
                      api-key: sk-or-test
                      model: deepseek/deepseek-r1
                      headers:
                        HTTP-Referer: https://example.com
                        X-Title: tau
                    claude-opus:
                      provider: anthropic
                      model: claude-opus-4-6
                """);

        String originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(TauApplication.class)
                .properties(
                        "tau.cli.enabled=false",
                        "tau.workspace-dir=" + workspace)
                .run()) {

            TauProperties properties = context.getBean(TauProperties.class);
            ModelClientRegistry registry = context.getBean(ModelClientRegistry.class);
            WorkspaceSandbox sandbox = context.getBean(WorkspaceSandbox.class);

            assertThat(properties.model()).isEqualTo("ollama-qwen");
            assertThat(properties.allowedRoots()).containsExactly("~/Documents/Shared Notes");
            assertThat(sandbox.allowedRoots()).singleElement().asString()
                    .endsWith("Documents/Shared Notes");
            assertThat(properties.models())
                    .containsKeys("gpt-4o", "gw-deepseek", "ollama-qwen", "openrouter-r1", "claude-opus");
            assertThat(properties.gateways()).containsKey("local-gateway");

            GatewayConfig gateway = properties.gateways().get("local-gateway");
            assertThat(gateway.baseUrl()).isEqualTo("https://gateway.example.test/v1");
            assertThat(gateway.isDiscoverModelsEnabled()).isFalse();
            assertThat(gateway.excludeOwners()).containsExactly("internal-bot");
            assertThat(gateway.excludeModels()).containsExactly("blocked-*");
            assertThat(gateway.auth())
                    .isEqualTo(new OAuthClientConfig(
                            "https://auth.example.test/oauth2/token", "tau", "test-secret", "models.invoke"));
            assertThat(gateway.findModelOverride("deepseek-ai/DeepSeek-V4").contextWindow()).isEqualTo(1_048_576);

            ModelDescriptor gwDeepseek = registry.describe("gw-deepseek");
            assertThat(gwDeepseek.provider()).isEqualTo(Provider.OPENAI);
            assertThat(gwDeepseek.gatewayName()).isEqualTo("local-gateway");
            assertThat(gwDeepseek.baseUrl()).isEqualTo("https://gateway.example.test/v1");
            assertThat(gwDeepseek.modelId()).isEqualTo("deepseek-ai/DeepSeek-V4");
            assertThat(gwDeepseek.contextWindow()).isEqualTo(1_048_576);
            assertThat(registry.excludedModelMessage("blocked-agent")).isPresent();

            ModelDescriptor gpt = registry.describe("gpt-4o");
            assertThat(gpt.provider()).isEqualTo(Provider.OPENAI);
            assertThat(gpt.modelId()).isEqualTo("gpt-4o");
            assertThat(gpt.baseUrl()).isEqualTo(ModelConfig.DEFAULT_OPENAI_BASE_URL);
            assertThat(properties.models().get("gpt-4o").resolvedTimeout()).isEqualTo(ModelConfig.DEFAULT_TIMEOUT);

            ModelDescriptor ollama = registry.describe("ollama-qwen");
            assertThat(ollama.provider()).isEqualTo(Provider.OPENAI);
            assertThat(ollama.modelId()).isEqualTo("qwen2.5-coder:32b");
            assertThat(ollama.baseUrl()).isEqualTo("http://localhost:11434/v1");
            assertThat(properties.models().get("ollama-qwen").resolvedTimeout()).isEqualTo(Duration.ofSeconds(900));

            assertThat(properties.models().get("openrouter-r1").headers())
                    .containsEntry("HTTP-Referer", "https://example.com")
                    .containsEntry("X-Title", "tau");

            ModelDescriptor claude = registry.describe("claude-opus");
            assertThat(claude.provider()).isEqualTo(Provider.ANTHROPIC);
            assertThat(claude.modelId()).isEqualTo("claude-opus-4-6");
            assertThat(claude.baseUrl()).isNull();

            // Building the stream validates the merged tool callbacks before any network I/O.
            for (String profile : List.of("claude-opus", "ollama-qwen")) {
                ChatClient client = registry.resolve(profile).chatClient();
                assertThatCode(() -> client.prompt("hello").stream())
                        .as("tool registration for %s", profile)
                        .doesNotThrowAnyException();
            }

            assertThat(properties.sessions().dir()).isEqualTo("~/custom-sessions");
            assertThat(properties.sessions().resolvedSessionsPath().toString()).endsWith("custom-sessions");
            assertThat(properties.sessions().compaction().maxTurns()).isEqualTo(12);
            assertThat(properties.sessions().compaction().keepLastTurns()).isEqualTo(4);
            assertThat(properties.sessions().compaction().maxTokens()).isEqualTo(50000);
            assertThat(properties.sessions().compaction().overlapSize()).isEqualTo(3);
            assertThat(properties.sessions().compaction().model()).isEqualTo("claude-opus");

            // Verify ~/.tau/AGENTS.md is discovered before workspace AGENTS.md and injected into prompts
            AgentsMdResolver resolver = context.getBean(AgentsMdResolver.class);
            AgentsMdSystemAdvisor advisor = context.getBean(AgentsMdSystemAdvisor.class);
            AgentsMdResolution resolution = resolver.resolve(workspace);
            List<AgentsMdResource> resources = resolution.resources();
            assertThat(resources).hasSize(2);
            assertThat(resources.get(0).location()).isEqualTo("~/.tau/AGENTS.md");
            assertThat(resources.get(1).location()).isEqualTo("AGENTS.md");

            AtomicReference<Prompt> capturedPrompt = new AtomicReference<>();
            ChatModel stubModel = prompt -> {
                capturedPrompt.set(prompt);
                return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
            };
            ChatClient.builder(stubModel)
                    .defaultSystem("Base system prompt")
                    .defaultAdvisors(advisor)
                    .build()
                    .prompt()
                    .user("hello")
                    .call()
                    .content();

            String systemText = capturedPrompt.get().getSystemMessage().getText();
            assertThat(systemText)
                    .contains("Base system prompt")
                    .contains("## ~/.tau/AGENTS.md")
                    .contains("Use clean Java.")
                    .contains("## AGENTS.md")
                    .contains("Keep tests fast.");
            assertThat(systemText.indexOf("Use clean Java.")).isLessThan(systemText.indexOf("Keep tests fast."));
        } finally {
            if (originalUserHome != null) {
                System.setProperty("user.home", originalUserHome);
            }
        }
    }
}
