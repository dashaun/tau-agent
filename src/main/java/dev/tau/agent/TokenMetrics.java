package dev.tau.agent;

import dev.tau.config.ModelClientRegistry.ResolvedModel;
import dev.tau.config.ModelConfig.Provider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import tools.jackson.databind.json.JsonMapper;

/** Metadata-only JSONL journal recording provider-reported token usage per model call. */
record TokenMetrics(JsonMapper mapper, Path directory) {

    private static final Logger logger = LoggerFactory.getLogger(TokenMetrics.class);

    void record(String sessionId, ResolvedModel model, ChatResponse response, Usage usage,
            String operation, boolean firstCall) {
        if (usage == null) {
            return;
        }
        long input = tokens(usage.getPromptTokens());
        long output = tokens(usage.getCompletionTokens());
        long cacheRead = tokens(usage.getCacheReadInputTokens());
        long cacheWrite = tokens(usage.getCacheWriteInputTokens());
        Provider provider = model.descriptor().provider();
        // OpenAI's prompt count includes cached tokens. Anthropic reports each bucket separately.
        if (provider == Provider.OPENAI) {
            input = Math.max(0, input - cacheRead - cacheWrite);
        }
        if (input + output + cacheRead + cacheWrite == 0) {
            return;
        }

        int toolCalls = response.getResult() == null ? 0 : response.getResult().getOutput().getToolCalls().size();
        var event = Map.ofEntries(
                Map.entry("id", UUID.randomUUID().toString()),
                Map.entry("timestamp", Instant.now().toString()),
                Map.entry("operation", operation),
                Map.entry("provider", provider.name().toLowerCase(java.util.Locale.ROOT)),
                Map.entry("model", model.modelId()),
                Map.entry("inputTokens", input),
                Map.entry("outputTokens", output),
                Map.entry("cacheReadTokens", cacheRead),
                Map.entry("cacheCreationTokens", cacheWrite),
                Map.entry("toolCalls", toolCalls),
                Map.entry("newTurn", firstCall));
        try {
            Files.createDirectories(directory);
            // The opening newline isolates an incomplete record left by an interrupted writer.
            Files.writeString(directory.resolve(sessionId + ".jsonl"),
                    "\n" + mapper.writeValueAsString(event) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.DSYNC);
        } catch (IOException ex) {
            logger.warn("Could not persist Tau token metrics for session {}", sessionId, ex);
        }
    }

    static long tokens(Number value) {
        return value == null ? 0L : Math.max(0L, value.longValue());
    }
}
