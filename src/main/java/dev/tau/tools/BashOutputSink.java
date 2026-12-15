package dev.tau.tools;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Shared bridge that streams {@code bash} tool output to whoever is rendering the current turn.
 *
 * <p>{@link CodingTools} emits chunks into the sink while a command runs; the agent loop attaches
 * a consumer (typically wired to a {@code ToolExecutionListener}) around the bash invocation and
 * detaches it afterwards. Only one consumer is attached at a time because Tau runs a single
 * agent turn per session.
 */
public final class BashOutputSink {

    private volatile Consumer<String> consumer;

    public void attach(Consumer<String> consumer) {
        this.consumer = Objects.requireNonNull(consumer, "consumer must not be null");
    }

    public void detach() {
        this.consumer = null;
    }

    public boolean hasConsumer() {
        return this.consumer != null;
    }

    /**
     * Emits one chunk of command output to the attached consumer, if any. Consumer exceptions
     * are swallowed so a rendering failure can never break command execution.
     */
    public void emit(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        Consumer<String> target = this.consumer;
        if (target == null) {
            return;
        }
        try {
            target.accept(chunk);
        } catch (RuntimeException ignored) {
            // Rendering failures must not affect the command result.
        }
    }
}