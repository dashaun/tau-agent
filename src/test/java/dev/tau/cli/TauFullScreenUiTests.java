package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tau.agent.AgentSession.ApprovalMode;
import dev.tau.agent.ToolApprovalHandler.ApprovalDecision;
import dev.tau.agent.ToolExecutionListener;
import dev.tau.cli.TauFullScreenUi.BusyTurnResult;
import dev.tau.cli.TauFullScreenUi.PaneLayout;
import dev.tau.cli.TauFullScreenUi.ScreenFrame;
import dev.tau.cli.TauFullScreenUi.SubmittedPrompt;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.jline.reader.impl.LineReaderImpl;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStyle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TauFullScreenUiTests {

    private static final String PASTE_START = LineReaderImpl.BRACKETED_PASTE_BEGIN;
    private static final String PASTE_END = LineReaderImpl.BRACKETED_PASTE_END;

    @Test
    void supportsFullScreenRejectsDumbTerminalsAndAcceptsSizedXterm() throws IOException {
        try (Terminal dumb = new DumbTerminal(
                        "dumb-test",
                        Terminal.TYPE_DUMB,
                        new ByteArrayInputStream(new byte[0]),
                        new ByteArrayOutputStream(),
                        StandardCharsets.UTF_8);
                Terminal xterm = xtermTerminal("", 120, 30)) {
            assertThat(TauFullScreenUi.supportsFullScreen(dumb)).isFalse();
            assertThat(TauFullScreenUi.supportsFullScreen(xterm)).isTrue();
        }
    }

    @Test
    void composesFullScreenFrameAndTogglesMouseTrackingOnOpenAndClose() throws IOException {
        FooterState footer = new FooterState(
                "claude-sonnet-4-6",
                24_000,
                200_000,
                Path.of("/Users/developer/projects/tau-agent"),
                "abc12345-6789-0000",
                ApprovalMode.AUTO_APPROVE);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Terminal terminal = xtermTerminal("", output, 110, 20)) {
            try (TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
                ui.open();
                assertThat(output.toString(StandardCharsets.UTF_8)).contains(TauFullScreenUi.MOUSE_TRACKING_ON);

                ui.appendOutputLine(AnsiStyle.brightCyan("   __"));
                ui.appendOutputLine(AnsiStyle.brightCyan("  / /_____ ___  __"));
                ui.appendOutputLine(AnsiStyle.brightCyan("/ /_/ /_/ / /_/ /") + "   " + AnsiStyle.cyan("v0.1.0-SNAPSHOT"));

                ScreenFrame frame = ui.composeFrame(110, 20, footer);
                assertThat(frame.lines()).hasSize(20);
                assertThat(frame.lines().get(0).toString()).isEqualTo("   __");
                assertThat(frame.lines().get(2).toString()).contains("v0.1.0-SNAPSHOT");

                // Bottom-up: row 19 = footer, row 18 = bottom separator, row 17 = input, row 16 = top separator
                String expectedRule = "─".repeat(110);
                assertThat(frame.lines().get(16).toString()).isEqualTo(expectedRule);
                assertThat(frame.lines().get(17).toString()).isEqualTo(" tau > ");
                assertThat(frame.lines().get(18).toString()).isEqualTo(expectedRule);
                assertThat(frame.lines().get(19).toString())
                        .contains("claude-sonnet-4-6")
                        .contains("24k/200k (12%)")
                        .contains("abc12345")
                        .contains("auto-approve");
                assertThat(frame.cursorRow()).isEqualTo(17);
                assertThat(frame.cursorCol()).isEqualTo(" tau > ".length());
            }
            assertThat(output.toString(StandardCharsets.UTF_8)).contains(TauFullScreenUi.MOUSE_TRACKING_OFF);
        }
    }

    @Test
    void readsPromptWithBracketedPasteCompactionAtomicBackspaceAndHistory(@TempDir Path tempDir)
            throws IOException {
        Path historyFile = tempDir.resolve("history");
        FooterState footer = sampleFooter();

        String firstInput = "Explain: " + PASTE_START + "line 1\r\nline 2\r\nline 3\r\n" + PASTE_END + "\r";
        // Paste 2 lines, backspace once (deletes entire placeholder), press Up to recall first prompt, submit
        String secondInput = PASTE_START + "temp1\ntemp2" + PASTE_END + "\u007f\u001b[A\r";
        String thirdInput = "\u0004";

        try (Terminal terminal = xtermTerminal(firstInput + secondInput + thirdInput, 120, 30);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, historyFile, footer)) {
            ui.open();

            Optional<SubmittedPrompt> first = ui.readPrompt(() -> footer);
            assertThat(first).isPresent();
            assertThat(first.get().displayLine()).isEqualTo("Explain: [pasted 3 lines]");
            assertThat(first.get().expandedLine()).isEqualTo("Explain: line 1\nline 2\nline 3\n");

            Optional<SubmittedPrompt> second = ui.readPrompt(() -> footer);
            assertThat(second).isPresent();
            assertThat(second.get().displayLine()).isEqualTo("Explain: [pasted 3 lines]");
            assertThat(second.get().expandedLine()).isEqualTo("Explain: line 1\nline 2\nline 3\n");

            assertThat(ui.readPrompt(() -> footer)).isEmpty();
        }
    }

    @Test
    void scrollsOutputViewportWithKeyboardAndPreservesPositionOnNewOutput() throws IOException {
        FooterState footer = sampleFooter();
        // PageUp -> Ctrl+D; Shift+Home -> Ctrl+D; Shift+End -> Ctrl+D
        String keys = "\u001b[5~\u0004\u001b[1;2H\u0004\u001b[1;2F\u0004";

        try (Terminal terminal = xtermTerminal(keys, 100, 12);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            ui.open();
            for (int i = 1; i <= 30; i++) {
                ui.appendOutputLine("line " + i);
            }

            // Initially pinned to bottom with no scroll badge
            ScreenFrame bottomFrame = ui.composeFrame(100, 12, footer);
            assertThat(bottomFrame.lines().get(7).toString()).isEqualTo("line 30");
            assertThat(bottomFrame.lines().get(8).toString()).isEqualTo("─".repeat(100));

            // PageUp scrolls up and displays scroll badge
            ui.readPrompt(() -> footer);
            ScreenFrame scrolled = ui.composeFrame(100, 12, footer);
            String scrolledBottomLine = scrolled.lines().get(7).toString();
            assertThat(scrolledBottomLine).isNotEqualTo("line 30");
            assertThat(scrolled.lines().get(8).toString()).contains("↑").contains("(PgDn)");

            // Streaming new output while scrolled up preserves reading position
            for (int i = 31; i <= 35; i++) {
                ui.appendOutputLine("line " + i);
            }
            assertThat(ui.composeFrame(100, 12, footer).lines().get(7).toString()).isEqualTo(scrolledBottomLine);

            // Shift+Home jumps to very top (line 1)
            ui.readPrompt(() -> footer);
            assertThat(ui.composeFrame(100, 12, footer).lines().get(0).toString()).isEqualTo("line 1");

            // Shift+End jumps back to bottom (line 35)
            ui.readPrompt(() -> footer);
            assertThat(ui.composeFrame(100, 12, footer).lines().get(7).toString()).isEqualTo("line 35");
        }
    }

    @Test
    void promptsInlineApprovalInFullScreenMode() throws IOException {
        FooterState footer = sampleFooter();
        try (Terminal terminal = xtermTerminal("maybe\ra\r", 100, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            ui.open();
            assertThat(ui.promptApproval("bash", () -> footer)).isEqualTo(ApprovalDecision.ALWAYS);
        }
    }

    @Test
    void routesToolCallsToHiddenRightSidePaneAndShowsCompactGreenSymbolsInMainPane() throws IOException {
        FooterState footer = sampleFooter();
        String keys = "\u0014\u0004\u0014\u0004";

        try (Terminal terminal = xtermTerminal(keys, 120, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            ui.open();
            assertThat(ui.isToolPaneOpen()).isFalse();

            ToolExecutionListener listener = ui.createToolExecutionListener();
            listener.onAssistantTextStart();
            ui.outputWriter().println("Checking workspace...");
            ui.outputWriter().flush();

            listener.onReadOnlyToolStart("readFile", "Reading pom.xml...", "{\"path\":\"pom.xml\"}");
            listener.onToolCompleted("readFile", true, "lines 1-40 of 120", false);

            listener.onReadOnlyToolStart("listFiles", "Listing files in src...", "{\"directory\":\"src\"}");
            listener.onToolCompleted("listFiles", true, "12 entries", false);

            listener.onMutatingToolCall("writeFile", "{\"path\":\"notes.txt\",\"content\":\"hi\"}");
            listener.onToolApproval("writeFile", ToolExecutionListener.ApprovalStatus.AUTO_APPROVED);
            listener.onToolExecuting("writeFile");
            listener.onToolCompleted("writeFile", false, "wrote 2 bytes", false);

            listener.onMutatingToolCall("bash", "{\"command\":\"rm -rf /\"}");
            listener.onToolApproval("bash", ToolExecutionListener.ApprovalStatus.USER_DECLINED);
            listener.onToolDeclined("bash");

            listener.onAssistantTextStart();
            ui.outputWriter().println("Done inspecting.");
            ui.outputWriter().flush();
            listener.onTurnFinished();

            assertThat(ui.toolCallCount()).isEqualTo(4);

            ScreenFrame hiddenFrame = ui.composeFrame(120, 20, footer);
            assertThat(joinFrame(hiddenFrame))
                    .contains("Checking workspace...")
                    .contains("● ● ▶ ✗")
                    .contains("Done inspecting.")
                    .contains("▶ 4 tools (^T)")
                    .doesNotContain("Reading pom.xml...")
                    .doesNotContain("{\"path\":\"pom.xml\"}")
                    .doesNotContain("Executing writeFile");

            AttributedString symbolRow = hiddenFrame.lines().stream()
                    .filter(line -> line.toString().contains("● ● ▶ ✗"))
                    .findFirst()
                    .orElseThrow();
            long greenStyle = AttributedStyle.DEFAULT.foreground(AttributedStyle.GREEN).getStyle();
            assertThat(symbolRow.styleAt(symbolRow.toString().indexOf('●')).getStyle()).isEqualTo(greenStyle);
            assertThat(symbolRow.styleAt(symbolRow.toString().indexOf('▶')).getStyle()).isEqualTo(greenStyle);

            // Ctrl+T opens right side pane with full tool execution details
            ui.readPrompt(() -> footer);
            assertThat(ui.isToolPaneOpen()).isTrue();
            PaneLayout layout = ui.computePaneLayout(120);
            assertThat(layout.splitActive()).isTrue();
            assertThat(joinFrame(ui.composeFrame(120, 28, footer)))
                    .contains("Tools (4)")
                    .contains("│")
                    .contains("┴")
                    .contains("Reading pom.xml...")
                    .contains("lines 1-40 of 120")
                    .contains("writeFile")
                    .contains("(auto-approved)")
                    .contains("wrote 2 bytes")
                    .contains("User declined bash.");

            // Ctrl+T again hides right side pane
            ui.readPrompt(() -> footer);
            assertThat(ui.isToolPaneOpen()).isFalse();
        }
    }

    @Test
    void scrollsMainAndToolPanesWithSgrAndX10MouseWheelEvents() throws IOException {
        FooterState footer = sampleFooter();
        String firstBatch = "\u001b[<64;10;5M\u001b[<0;10;5M\u001b[<0;10;5m\u001b[<64;95;5M\u0004";
        String x10WheelUp = "\u001b[M" + (char) (32 + 64) + (char) (32 + 5) + (char) (32 + 5);
        String secondBatch = "\u001b[<65;10;5M" + x10WheelUp + "ok\r";

        try (Terminal terminal = xtermTerminal(firstBatch + secondBatch, 110, 14);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            ui.open();
            ui.setToolPaneOpen(true);

            for (int i = 1; i <= 30; i++) {
                ui.appendOutputLine("main line " + i);
            }
            for (int i = 1; i <= 25; i++) {
                ui.appendToolLogLine("tool line " + i);
            }

            ScreenFrame bottomFrame = ui.composeFrame(110, 14, footer);
            assertThat(bottomFrame.lines().get(9).toString()).contains("main line 30").contains("tool line 25");

            ui.readPrompt(() -> footer);
            ScreenFrame scrolledFrame = ui.composeFrame(110, 14, footer);
            assertThat(scrolledFrame.lines().get(9).toString()).contains("main line 27").contains("tool line 22");
            assertThat(scrolledFrame.lines().get(10).toString()).contains("↑ 3 lines").contains("┴").contains("↑ 3");

            Optional<SubmittedPrompt> submitted = ui.readPrompt(() -> footer);
            assertThat(submitted).map(SubmittedPrompt::displayLine).contains("ok");
        }
    }

    @Test
    void allowsTogglingToolPaneDuringBusyTurnApprovalPrompt() throws Exception {
        FooterState footer = sampleFooter();
        PipedOutputStream keyWriter = new PipedOutputStream();
        PipedInputStream keyReader = new PipedInputStream(keyWriter);
        CountDownLatch workerStarted = new CountDownLatch(1);

        try (Terminal terminal = pipedTerminal(keyReader, 100, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            ui.open();
            assertThat(ui.isToolPaneOpen()).isFalse();

            Thread.ofVirtual().start(() -> {
                try {
                    workerStarted.await(2, TimeUnit.SECONDS);
                    waitForCondition(
                            () -> joinFrame(ui.composeFrame(100, 20, footer)).contains("Allow writeFile"),
                            2_000);
                    keyWriter.write("\u0014y\r".getBytes(StandardCharsets.UTF_8));
                    keyWriter.flush();
                } catch (Exception ignored) {
                }
            });

            AtomicReference<ApprovalDecision> recordedDecision = new AtomicReference<>();
            ui.runBusyTurn(
                    () -> {
                        workerStarted.countDown();
                        recordedDecision.set(ui.requestApprovalFromWorker("writeFile"));
                    },
                    () -> footer);

            assertThat(recordedDecision.get()).isEqualTo(ApprovalDecision.YES);
            assertThat(ui.isToolPaneOpen()).isTrue();
        }
    }

    @Test
    void allowsTypingAndFifoQueueingWhileBusyWithAnimatedFooterSpinnerAndLiveContext() throws Exception {
        AtomicLong liveTokens = new AtomicLong(10_000L);
        Supplier<FooterState> footerSupplier = () -> new FooterState(
                "claude-sonnet-4-6",
                liveTokens.get(),
                200_000,
                Path.of("/Users/developer/projects/tau"),
                "sess-1234",
                ApprovalMode.AUTO_APPROVE);

        PipedOutputStream keyWriter = new PipedOutputStream();
        PipedInputStream keyReader = new PipedInputStream(keyWriter);
        CountDownLatch turnEntered = new CountDownLatch(1);
        CountDownLatch releaseTurn = new CountDownLatch(1);

        try (Terminal terminal = pipedTerminal(keyReader, 130, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footerSupplier.get())) {
            ui.open();
            ui.setBusy(true, "thinking...", footerSupplier.get());

            ScreenFrame busyFrame0 = ui.composeFrame(130, 20, footerSupplier.get());
            assertThat(busyFrame0.lines().get(17).toString()).isEqualTo(" tau > ");
            assertThat(busyFrame0.lines().get(19).toString())
                    .contains("⠋ thinking...")
                    .contains("(Esc cancel)")
                    .contains("10k/200k (5%)");

            ui.advanceSpinnerFrame();
            liveTokens.set(40_000L);
            assertThat(ui.composeFrame(130, 20, footerSupplier.get()).lines().get(19).toString())
                    .contains("⠙ thinking...")
                    .contains("40k/200k (20%)");

            Thread.ofVirtual().start(() -> {
                try {
                    turnEntered.await(2, TimeUnit.SECONDS);
                    keyWriter.write("first follow-up\rsecond follow-up\r".getBytes(StandardCharsets.UTF_8));
                    keyWriter.flush();
                    waitForCondition(() -> ui.queuedPromptCount() >= 2, 2_000);
                } catch (Exception ignored) {
                } finally {
                    releaseTurn.countDown();
                }
            });

            BusyTurnResult result = ui.runBusyTurn(
                    cancelSignal -> {
                        turnEntered.countDown();
                        try {
                            releaseTurn.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    },
                    footerSupplier);

            assertThat(result).isEqualTo(BusyTurnResult.COMPLETED);
            assertThat(ui.queuedPromptCount()).isEqualTo(2);
            assertThat(ui.composeFrame(130, 20, footerSupplier.get()).lines().get(16).toString())
                    .contains("2 queued (Tab send now)");

            assertThat(ui.pollQueuedPrompt()).map(SubmittedPrompt::expandedLine).contains("first follow-up");
            assertThat(ui.pollQueuedPrompt()).map(SubmittedPrompt::expandedLine).contains("second follow-up");
            assertThat(ui.pollQueuedPrompt()).isEmpty();
        }
    }

    @Test
    void tabCompletesSlashCommandNamesInFullScreenInput() throws IOException {
        FooterState footer = sampleFooter();
        try (Terminal terminal = xtermTerminal("/ex\t\r", 110, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer, completionModelNames())) {
            ui.open();
            Optional<SubmittedPrompt> prompt = ui.readPrompt(() -> footer);
            assertThat(prompt).isPresent();
            assertThat(prompt.get().displayLine()).isEqualTo("/exit");
        }
    }

    @Test
    void tabCompletesModelNameAfterSlashModelInFullScreenInput() throws IOException {
        FooterState footer = sampleFooter();
        try (Terminal terminal = xtermTerminal("/model cla\t\r", 110, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer, completionModelNames())) {
            ui.open();
            Optional<SubmittedPrompt> prompt = ui.readPrompt(() -> footer);
            assertThat(prompt).isPresent();
            assertThat(prompt.get().displayLine()).isEqualTo("/model claude-sonnet-4-6");
        }
    }

    @Test
    void tabCyclesThroughMultipleModelMatchesInFullScreenInput() throws IOException {
        FooterState footer = sampleFooter();
        try (Terminal terminal = xtermTerminal("/model ol\t\t\r", 110, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer, completionModelNames())) {
            ui.open();
            Optional<SubmittedPrompt> prompt = ui.readPrompt(() -> footer);
            assertThat(prompt).isPresent();
            // Two matches for "ol": first Tab picks ollama-qwen3-32b, second Tab cycles to gemma
            assertThat(prompt.get().displayLine()).isEqualTo("/model ollama-gemma-4");
        }
    }

    @Test
    void tabOnPlainPromptStillSendsImmediatelyInFullScreenInput() throws IOException {
        FooterState footer = sampleFooter();
        try (Terminal terminal = xtermTerminal("hello world\t", 110, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer, completionModelNames())) {
            ui.open();
            Optional<SubmittedPrompt> prompt = ui.readPrompt(() -> footer);
            assertThat(prompt).isPresent();
            assertThat(prompt.get().displayLine()).isEqualTo("hello world");
        }
    }

    @Test
    void tabCompletesModelNameWhileBusyWithoutEnqueueingOrSending() throws Exception {
        FooterState footer = sampleFooter();
        PipedOutputStream keyWriter = new PipedOutputStream();
        PipedInputStream keyReader = new PipedInputStream(keyWriter);
        CountDownLatch turnEntered = new CountDownLatch(1);
        CountDownLatch releaseTurn = new CountDownLatch(1);

        try (Terminal terminal = pipedTerminal(keyReader, 110, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer, completionModelNames())) {
            ui.open();
            ui.setBusy(true, "thinking...", footer);

            Thread.ofVirtual().start(() -> {
                try {
                    turnEntered.await(2, TimeUnit.SECONDS);
                    keyWriter.write("/model ol\t".getBytes(StandardCharsets.UTF_8));
                    keyWriter.flush();
                    waitForCondition(
                            () -> ui.composeFrame(110, 20, footer).lines().get(17).toString()
                                    .contains("ollama-qwen3-32b"),
                            2_000);
                } catch (Exception ignored) {
                } finally {
                    releaseTurn.countDown();
                }
            });

            BusyTurnResult result = ui.runBusyTurn(
                    cancelSignal -> {
                        turnEntered.countDown();
                        try {
                            releaseTurn.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    },
                    () -> footer);

            assertThat(result).isEqualTo(BusyTurnResult.COMPLETED);
            assertThat(ui.queuedPromptCount()).isZero();

            // Enter now submits the completed line
            keyWriter.write("\r".getBytes(StandardCharsets.UTF_8));
            keyWriter.flush();
            Optional<SubmittedPrompt> prompt = ui.readPrompt(() -> footer);
            assertThat(prompt).isPresent();
            assertThat(prompt.get().displayLine()).isEqualTo("/model ollama-qwen3-32b");
        }
    }

    @Test
    void cancelsBusyTurnWithEscapeAndSupportsImmediateSendWithTab() throws Exception {
        FooterState footer = sampleFooter();

        // Part 1: Esc cancels active turn
        PipedOutputStream escWriter = new PipedOutputStream();
        PipedInputStream escReader = new PipedInputStream(escWriter);
        CountDownLatch escEntered = new CountDownLatch(1);
        CountDownLatch escDone = new CountDownLatch(1);
        AtomicBoolean sawCancel = new AtomicBoolean(false);
        try (Terminal terminal = pipedTerminal(escReader, 110, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            ui.open();
            ui.setBusy(true, "thinking...", footer);

            Thread.ofVirtual().start(() -> {
                try {
                    escEntered.await(2, TimeUnit.SECONDS);
                    escWriter.write("\u001b".getBytes(StandardCharsets.UTF_8));
                    escWriter.flush();
                    escDone.await(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            });

            BusyTurnResult result = ui.runBusyTurn(
                    cancelSignal -> {
                        escEntered.countDown();
                        waitForCondition(cancelSignal, 3_000);
                        sawCancel.set(cancelSignal.getAsBoolean());
                    },
                    () -> footer);

            escDone.countDown();
            assertThat(sawCancel.get()).isTrue();
            assertThat(result).isEqualTo(BusyTurnResult.CANCELLED);
        }

        // Part 2: Queue a message then press Tab to send queued message immediately
        PipedOutputStream sendWriter = new PipedOutputStream();
        PipedInputStream sendReader = new PipedInputStream(sendWriter);
        CountDownLatch sendEntered = new CountDownLatch(1);
        CountDownLatch sendDone = new CountDownLatch(1);
        try (Terminal terminal = pipedTerminal(sendReader, 110, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            ui.open();
            ui.setBusy(true, "thinking...", footer);

            Thread.ofVirtual().start(() -> {
                try {
                    sendEntered.await(2, TimeUnit.SECONDS);
                    sendWriter.write("priority message\r\t".getBytes(StandardCharsets.UTF_8));
                    sendWriter.flush();
                    sendDone.await(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            });

            BusyTurnResult result = ui.runBusyTurn(
                    cancelSignal -> {
                        sendEntered.countDown();
                        waitForCondition(cancelSignal, 3_000);
                    },
                    () -> footer);

            sendDone.countDown();
            assertThat(result).isEqualTo(BusyTurnResult.SEND_QUEUED_NOW);
            assertThat(ui.pollQueuedPrompt()).map(SubmittedPrompt::expandedLine).contains("priority message");
        }
    }

    @Test
    void keepsManyToolCallSymbolsOnASingleLineWithoutWrapping() throws IOException {
        FooterState footer = sampleFooter();
        try (Terminal terminal = xtermTerminal("", 60, 16);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            ui.open();
            ToolExecutionListener listener = ui.createToolExecutionListener();

            ui.outputWriter().println("Starting...");
            ui.outputWriter().flush();
            for (int i = 0; i < 45; i++) {
                listener.onReadOnlyToolStart("readFile", "Reading file " + i, "{\"path\":\"f" + i + "\"}");
                listener.onToolCompleted("readFile", true, "ok", false);
            }
            listener.onAssistantTextStart();
            ui.outputWriter().println("Finished.");
            ui.outputWriter().flush();
            listener.onTurnFinished();

            ScreenFrame frame = ui.composeFrame(60, 16, footer);
            var symbolRows = frame.lines().stream()
                    .filter(line -> line.toString().contains("●"))
                    .toList();
            assertThat(symbolRows).hasSize(1);
            assertThat(symbolRows.getFirst().columnLength()).isLessThanOrEqualTo(60);
            assertThat(symbolRows.getFirst().toString()).startsWith("+");
        }
    }

    @Test
    void stylesTypedInputInSpringGreenAndEnforcesCleanToolAndTurnSpacing() throws IOException {
        FooterState footer = sampleFooter();
        try (Terminal terminal = xtermTerminal("", 100, 20);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer)) {
            ui.open();
            ui.restoreInputIfEmpty("check pom.xml");

            AttributedString inputRow = ui.composeFrame(100, 20, footer).lines().get(17);
            assertThat(inputRow.toString()).isEqualTo(" tau > check pom.xml");
            assertThat(inputRow.styleAt(inputRow.toString().indexOf("check")).getStyle())
                    .isEqualTo(TauFullScreenUi.USER_INPUT_STYLE.getStyle());

            ui.outputWriter().println(TauReplRunner.formatUserInputLine("check pom.xml"));
            ui.outputWriter().flush();

            ToolExecutionListener listener = ui.createToolExecutionListener();
            listener.onReadOnlyToolStart("readFile", "Reading pom.xml...", "{\"path\":\"pom.xml\"}");
            listener.onToolCompleted("readFile", true, "ok", false);
            listener.onReadOnlyToolStart("listFiles", "Listing src...", "{\"directory\":\"src\"}");
            listener.onToolCompleted("listFiles", true, "ok", false);
            listener.onAssistantTextStart();
            ui.outputWriter().println("Model reply line.\n");
            ui.outputWriter().flush();
            listener.onTurnFinished();

            ui.ensureSingleBlankLine();
            ui.outputWriter().println(TauReplRunner.formatUserInputLine("next question"));
            ui.outputWriter().flush();

            ScreenFrame frame = ui.composeFrame(100, 20, footer);
            assertThat(frame.lines().get(0).toString()).isEqualTo("tau > check pom.xml");
            assertThat(frame.lines().get(0).styleAt(frame.lines().get(0).toString().indexOf("check")).getStyle())
                    .isEqualTo(TauFullScreenUi.USER_INPUT_STYLE.getStyle());
            assertThat(frame.lines().get(1).toString()).isEqualTo("● ●");
            assertThat(frame.lines().get(2).toString()).isEmpty();
            assertThat(frame.lines().get(3).toString()).isEqualTo("Model reply line.");
            assertThat(frame.lines().get(3).styleAt(0)).isEqualTo(AttributedStyle.DEFAULT);
            assertThat(frame.lines().get(4).toString()).isEmpty();
            assertThat(frame.lines().get(5).toString()).isEqualTo("tau > next question");
        }
    }

    @Test
    void clickDragHighlightsTextAndCopiesToClipboardRespectingSplitPanes() throws IOException {
        FooterState footer = sampleFooter();
        AtomicReference<String> copied = new AtomicReference<>();

        String singleLineDrag = "\u001b[<0;7;1M\u001b[<32;11;1M\u001b[<0;11;1m\u0004";
        String multiLineSplitDrag = "\u001b[<0;1;1M\u001b[<32;11;2M\u001b[<0;11;2m\u0004";
        String plainClick = "\u001b[<0;1;1M\u001b[<0;1;1m\u0004";

        try (Terminal terminal = xtermTerminal(singleLineDrag + multiLineSplitDrag + plainClick, 100, 14);
                TauFullScreenUi ui = new TauFullScreenUi(terminal, null, footer, new PasteStore(), copied::set)) {
            ui.open();
            ui.appendOutputLine("hello world from tau");
            ui.appendOutputLine("second line here");
            ui.appendToolLogLine("tool detail should not bleed");

            // Single-line drag highlights "world" and copies it
            ui.readPrompt(() -> footer);
            assertThat(copied.get()).isEqualTo("world");

            ScreenFrame highlightedFrame = ui.composeFrame(100, 14, footer);
            AttributedString row0 = highlightedFrame.lines().get(0);
            long inverseMask = AttributedStyle.INVERSE.getStyle();
            assertThat(row0.styleAt(0).getStyle() & inverseMask).isZero();
            assertThat(row0.styleAt(6).getStyle() & inverseMask).isNotZero();
            assertThat(row0.styleAt(10).getStyle() & inverseMask).isNotZero();
            assertThat(row0.styleAt(11).getStyle() & inverseMask).isZero();
            assertThat(highlightedFrame.lines().get(10).toString()).contains("✓ copied");

            // Split-pane multi-line drag excludes divider and right tool pane
            ui.setToolPaneOpen(true);
            ui.readPrompt(() -> footer);
            assertThat(copied.get()).isEqualTo("hello world from tau\nsecond line");

            // Plain click clears highlight without overwriting clipboard
            ui.readPrompt(() -> footer);
            assertThat(copied.get()).isEqualTo("hello world from tau\nsecond line");
            assertThat(ui.composeFrame(100, 14, footer).lines().get(0).styleAt(0).getStyle() & inverseMask).isZero();
        }
    }

    private static void waitForCondition(BooleanSupplier condition, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(2);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static String joinFrame(ScreenFrame frame) {
        StringBuilder sb = new StringBuilder();
        for (AttributedString line : frame.lines()) {
            sb.append(line.toString()).append('\n');
        }
        return sb.toString();
    }

    private static Supplier<List<String>> completionModelNames() {
        return () -> List.of("claude-sonnet-4-6", "ollama-qwen3-32b", "ollama-gemma-4");
    }

    private static FooterState sampleFooter() {
        return new FooterState(
                "claude-sonnet-4-6",
                0,
                200_000,
                Path.of("/Users/developer/projects/tau"),
                "sess-1234",
                ApprovalMode.AUTO_APPROVE);
    }

    private static Terminal xtermTerminal(String input, int cols, int rows) throws IOException {
        return xtermTerminal(input, new ByteArrayOutputStream(), cols, rows);
    }

    private static Terminal xtermTerminal(String input, ByteArrayOutputStream output, int cols, int rows)
            throws IOException {
        Terminal terminal = new DumbTerminal(
                "tau-test",
                "xterm-256color",
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                output,
                StandardCharsets.UTF_8);
        terminal.setSize(new Size(cols, rows));
        return terminal;
    }

    private static Terminal pipedTerminal(PipedInputStream input, int cols, int rows) throws IOException {
        Terminal terminal = new DumbTerminal(
                "tau-test",
                "xterm-256color",
                input,
                new ByteArrayOutputStream(),
                StandardCharsets.UTF_8);
        terminal.setSize(new Size(cols, rows));
        return terminal;
    }
}
