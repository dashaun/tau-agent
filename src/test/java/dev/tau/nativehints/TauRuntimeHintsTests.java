package dev.tau.nativehints;

import static org.assertj.core.api.Assertions.assertThat;

import com.openai.core.JsonValue;
import com.openai.models.ErrorObject;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionMessage;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.completions.CompletionUsage;
import dev.tau.cli.TauCliOptions;
import dev.tau.config.GatewayConfig;
import dev.tau.config.ModelConfig;
import dev.tau.config.OAuthClientConfig;
import dev.tau.config.SessionProperties;
import dev.tau.config.TauProperties;
import dev.tau.session.FileSessionRepository;
import dev.tau.tools.CodingTools;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class TauRuntimeHintsTests {

    private static RuntimeHints hints;

    @BeforeAll
    static void registerHintsOnce() {
        hints = new RuntimeHints();
        new TauRuntimeHints().registerHints(hints, TauRuntimeHints.class.getClassLoader());
    }

    @Test
    void registersPutAdditionalPropertyOnOpenAiChatCompletionModels() throws Exception {
        List<Class<?>> openAiModelsWithAdditionalProperties = List.of(
                ChatCompletionChunk.class,
                ChatCompletionChunk.Choice.class,
                ChatCompletionChunk.Choice.Delta.class,
                ChatCompletionChunk.Choice.Delta.ToolCall.class,
                ChatCompletionChunk.Choice.Delta.ToolCall.Function.class,
                ChatCompletion.class,
                ChatCompletion.Choice.class,
                ChatCompletionMessage.class,
                ChatCompletionMessageFunctionToolCall.class,
                ChatCompletionMessageFunctionToolCall.Function.class,
                CompletionUsage.class,
                CompletionUsage.PromptTokensDetails.class,
                CompletionUsage.CompletionTokensDetails.class,
                ErrorObject.class);

        for (Class<?> modelClass : openAiModelsWithAdditionalProperties) {
            Method putAdditionalProperty =
                    modelClass.getDeclaredMethod("putAdditionalProperty", String.class, JsonValue.class);
            assertThat(RuntimeHintsPredicates.reflection().onMethodInvocation(putAdditionalProperty))
                    .as("putAdditionalProperty reflection hint for %s", modelClass.getName())
                    .accepts(hints);
        }
    }

    @Test
    void registersTauCoreTypesAndResources() {
        List<Class<?>> coreTypes = List.of(
                CodingTools.class,
                TauProperties.class,
                SessionProperties.class,
                GatewayConfig.class,
                OAuthClientConfig.class,
                ModelConfig.class,
                FileSessionRepository.StoredSessionFile.class,
                SessionEventCodec.MessageBody.class,
                ToolCallPart.class);
        for (Class<?> type : coreTypes) {
            assertThat(RuntimeHintsPredicates.reflection().onType(type))
                    .as("reflection hint for %s", type.getName())
                    .accepts(hints);
        }
        assertThat(RuntimeHintsPredicates.resource().forResource("AGENTS.md")).accepts(hints);
        assertThat(RuntimeHintsPredicates.resource().forResource(TauCliOptions.BUILD_INFO_RESOURCE))
                .accepts(hints);
    }
}
