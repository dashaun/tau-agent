package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SlashCommandCompletionTests {

    private static final List<String> MODELS =
            List.of("claude-sonnet-4-6", "claude-opus-4-1", "ollama-qwen3-32b");

    private static Optional<SlashCommandCompletion.Completion> find(String buffer, int cursor) {
        return SlashCommandCompletion.find(buffer, cursor, () -> MODELS);
    }

    @Test
    void bareSlashOffersAllCommands() {
        SlashCommandCompletion.Completion completion = find("/", 1).orElseThrow();
        assertThat(completion.candidates()).containsExactlyElementsOf(SlashCommandCompletion.SLASH_COMMANDS);
        assertThat(completion.wordStart()).isZero();
        assertThat(completion.wordEnd()).isEqualTo(1);
    }

    @Test
    void commandPrefixFiltersToMatchingCommands() {
        SlashCommandCompletion.Completion completion = find("/mo", 3).orElseThrow();
        assertThat(completion.candidates()).containsExactly("/model");
    }

    @Test
    void exactCommandStillCompletesItself() {
        SlashCommandCompletion.Completion completion = find("/model", 6).orElseThrow();
        assertThat(completion.candidates()).containsExactly("/model");
    }

    @Test
    void caseInsensitiveCommandMatching() {
        SlashCommandCompletion.Completion completion = find("/MODE", 5).orElseThrow();
        assertThat(completion.candidates()).containsExactly("/model");
    }

    @Test
    void modelArgumentCompletesModelNames() {
        SlashCommandCompletion.Completion completion = find("/model cl", 9).orElseThrow();
        assertThat(completion.candidates()).containsExactly("claude-sonnet-4-6", "claude-opus-4-1");
        assertThat(completion.wordStart()).isEqualTo(7);
        assertThat(completion.wordEnd()).isEqualTo(9);
    }

    @Test
    void modelArgumentIncludesRefresh() {
        SlashCommandCompletion.Completion completion = find("/model r", 8).orElseThrow();
        assertThat(completion.candidates()).containsExactly("refresh");
    }

    @Test
    void exactModelStillCompletesItself() {
        SlashCommandCompletion.Completion completion = find("/model claude-sonnet-4-6", 23).orElseThrow();
        assertThat(completion.candidates()).containsExactly("claude-sonnet-4-6");
    }

    @Test
    void modelArgumentWithNoMatchReturnsEmpty() {
        assertThat(find("/model zzz", 11)).isEmpty();
    }

    @Test
    void cursorInsideWordUsesOnlyTypedPrefix() {
        SlashCommandCompletion.Completion completion = find("/model claude", 13).orElseThrow();
        assertThat(completion.candidates()).containsExactly("claude-sonnet-4-6", "claude-opus-4-1");
        assertThat(completion.wordStart()).isEqualTo(7);
        assertThat(completion.wordEnd()).isEqualTo(13);
    }

    @Test
    void secondWordOfOtherCommandDoesNotComplete() {
        assertThat(find("/compact 2", 10)).isEmpty();
    }

    @Test
    void plainPromptDoesNotComplete() {
        assertThat(find("explain this", 12)).isEmpty();
    }

    @Test
    void multiLineBufferDoesNotComplete() {
        assertThat(find("explain\n/model cl", 15)).isEmpty();
    }

    @Test
    void pastePlaceholderIsSkipped() {
        assertThat(find("/model [pasted 3 lines]", 23)).isEmpty();
    }
}
