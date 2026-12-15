package dev.tau.cli;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tau.cli.TauCliOptions.Action;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class TauCliOptionsTests {

    @Test
    void resolveActionRecognizesHelpAndVersionFlagsBeforePrompts() {
        assertThat(TauCliOptions.resolveAction(new String[] {"-v"})).isEqualTo(Action.VERSION);
        assertThat(TauCliOptions.resolveAction(new String[] {"--version"})).isEqualTo(Action.VERSION);
        assertThat(TauCliOptions.resolveAction(new String[] {"-h"})).isEqualTo(Action.HELP);
        assertThat(TauCliOptions.resolveAction(new String[] {"--help"})).isEqualTo(Action.HELP);
        assertThat(TauCliOptions.resolveAction(new String[] {"--tau.model=ollama-qwen", "-v"}))
                .isEqualTo(Action.VERSION);
        assertThat(TauCliOptions.resolveAction(new String[] {"--tau.workspace-dir=/tmp", "--help"}))
                .isEqualTo(Action.HELP);
        assertThat(TauCliOptions.resolveAction(new String[] {"-f", "prompt.md", "-h"}))
                .isEqualTo(Action.HELP);
        assertThat(TauCliOptions.resolveAction(new String[] {"-f", "-v"})).isEqualTo(Action.RUN);
    }

    @Test
    void resolveActionStopsAtPositionalPromptOrDoubleDash() {
        assertThat(TauCliOptions.resolveAction(null)).isEqualTo(Action.RUN);
        assertThat(TauCliOptions.resolveAction(new String[] {})).isEqualTo(Action.RUN);
        assertThat(TauCliOptions.resolveAction(new String[] {"explain", "-v"})).isEqualTo(Action.RUN);
        assertThat(TauCliOptions.resolveAction(new String[] {"explain -h"})).isEqualTo(Action.RUN);
        assertThat(TauCliOptions.resolveAction(new String[] {"--", "-h"})).isEqualTo(Action.RUN);
        assertThat(TauCliOptions.resolveAction(new String[] {"--", "-v"})).isEqualTo(Action.RUN);
        assertThat(TauCliOptions.resolveAction(new String[] {"--tau.model=ollama-qwen"})).isEqualTo(Action.RUN);
    }

    @Test
    void handleImmediateFlagsHandlesVersionHelpAndNormalRuns() {
        Capture version = captureImmediateFlags("-v");
        assertThat(version.handled()).isTrue();
        assertThat(version.output().trim()).startsWith("tau ").isEqualTo(TauCliOptions.versionText());
        assertThat(TauCliOptions.version()).isNotBlank().isNotEqualTo("unknown");

        Capture help = captureImmediateFlags("-h");
        assertThat(help.handled()).isTrue();
        assertThat(help.output())
                .contains("Usage:")
                .contains("-h, --help")
                .contains("-v, --version")
                .contains("-f, --file <path>")
                .contains("--session=<id>")
                .contains("--tau.model=<name>")
                .contains("--tau.workspace-dir=<path>")
                .contains("--tau.allowed-roots=<paths>")
                .contains("--tau.sessions.dir=<path>")
                .contains("ANTHROPIC_API_KEY");

        Capture normal = captureImmediateFlags("explain pom.xml");
        assertThat(normal.handled()).isFalse();
        assertThat(normal.output()).isEmpty();
    }

    @Test
    void resolveVersionFollowsBuildInfoThenImplementationVersionThenUnknown() {
        ByteArrayInputStream buildInfo = new ByteArrayInputStream("build.version=1.2.3\n".getBytes(StandardCharsets.UTF_8));
        assertThat(TauCliOptions.resolveVersion(buildInfo, "0.9.0")).isEqualTo("1.2.3");

        ByteArrayInputStream blankBuildInfo = new ByteArrayInputStream("build.version=   \n".getBytes(StandardCharsets.UTF_8));
        assertThat(TauCliOptions.resolveVersion(blankBuildInfo, "0.9.0")).isEqualTo("0.9.0");

        assertThat(TauCliOptions.resolveVersion(null, "0.9.0")).isEqualTo("0.9.0");
        assertThat(TauCliOptions.resolveVersion(null, "  ")).isEqualTo("unknown");
        assertThat(TauCliOptions.resolveVersion(null, null)).isEqualTo("unknown");
    }

    private record Capture(boolean handled, String output) {}

    private static Capture captureImmediateFlags(String... args) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        boolean handled = TauCliOptions.handleImmediateFlags(args, new PrintStream(buffer, true, StandardCharsets.UTF_8));
        return new Capture(handled, buffer.toString(StandardCharsets.UTF_8));
    }
}
