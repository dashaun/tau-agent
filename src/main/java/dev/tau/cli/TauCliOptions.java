package dev.tau.cli;

import dev.tau.TauApplication;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.util.Objects;
import java.util.Properties;

/**
 * Handles top-level command-line flags ({@code -h}/{@code --help} and {@code -v}/{@code --version})
 * before booting the Spring application context.
 */
public final class TauCliOptions {

    public static final String BUILD_INFO_RESOURCE = "META-INF/build-info.properties";

    private TauCliOptions() {}

    /**
     * Immediate CLI action resolved from raw command-line arguments.
     */
    public enum Action {
        RUN,
        HELP,
        VERSION
    }

    /**
     * Inspects leading command-line flags and writes help or version output if requested.
     *
     * @return {@code true} if an immediate flag was handled and the process should exit cleanly
     */
    public static boolean handleImmediateFlags(String[] args, PrintStream out) {
        Objects.requireNonNull(out, "out must not be null");
        return switch (resolveAction(args)) {
            case HELP -> {
                out.print(helpText());
                out.flush();
                yield true;
            }
            case VERSION -> {
                out.println(versionText());
                out.flush();
                yield true;
            }
            case RUN -> false;
        };
    }

    /**
     * Resolves whether leading option arguments request help, version, or normal execution.
     * Option scanning stops at {@code --} or the first positional prompt argument so prompts
     * such as {@code tau explain -v} are not intercepted.
     */
    public static Action resolveAction(String[] args) {
        if (args == null || args.length == 0) {
            return Action.RUN;
        }
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null || arg.isEmpty()) {
                continue;
            }
            if ("--".equals(arg)) {
                return Action.RUN;
            }
            if ("-h".equals(arg) || "--help".equals(arg)) {
                return Action.HELP;
            }
            if ("-v".equals(arg) || "--version".equals(arg)) {
                return Action.VERSION;
            }
            if ("-f".equals(arg) || "--file".equals(arg) || "--session".equals(arg)) {
                i++;
                continue;
            }
            if (!arg.startsWith("-") || "-".equals(arg)) {
                return Action.RUN;
            }
        }
        return Action.RUN;
    }

    /**
     * Returns the formatted version line printed for {@code -v} / {@code --version}.
     */
    public static String versionText() {
        return "tau " + version();
    }

    /**
     * Resolves the application version from Spring Boot's {@code META-INF/build-info.properties},
     * falling back to JAR package metadata or {@code "unknown"}.
     */
    public static String version() {
        ClassLoader classLoader = TauCliOptions.class.getClassLoader();
        Package pkg = TauApplication.class.getPackage();
        String implementationVersion = pkg != null ? pkg.getImplementationVersion() : null;
        try (InputStream stream = classLoader != null ? classLoader.getResourceAsStream(BUILD_INFO_RESOURCE) : null) {
            return resolveVersion(stream, implementationVersion);
        } catch (IOException ignored) {
            return resolveVersion(null, implementationVersion);
        }
    }

    static String resolveVersion(InputStream buildInfoStream, String implementationVersion) {
        if (buildInfoStream != null) {
            Properties props = new Properties();
            try {
                props.load(buildInfoStream);
                String buildVersion = props.getProperty("build.version");
                if (buildVersion != null && !buildVersion.isBlank()) {
                    return buildVersion.trim();
                }
            } catch (IOException ignored) {
                // Fall back to JAR implementation version below
            }
        }
        if (implementationVersion != null && !implementationVersion.isBlank()) {
            return implementationVersion.trim();
        }
        return "unknown";
    }

    /**
     * Returns the CLI usage and option reference printed for {@code -h} / {@code --help}.
     */
    public static String helpText() {
        return """
                Usage:
                  tau [options] [prompt...]

                Start Tau in interactive REPL mode when no prompt is provided, or run a
                single prompt in one-shot mode.

                Options:
                  -h, --help                         Show this help message and exit
                  -v, --version                      Print the tau version and exit
                  -f, --file <path>                  Read one-shot prompt from a file (e.g. prompt.md)
                  --session=<id>                     Resume an existing session (by ID or prefix) or start a named session

                Configuration Options:
                  --tau.model=<name>                 Startup model profile or Anthropic model ID
                                                     (default: claude-sonnet-4-6, or TAU_MODEL)
                  --tau.workspace-dir=<path>         Workspace root directory (default: current directory)
                  --tau.allowed-roots=<paths>        Comma-separated extra directories for file tools
                  --tau.config-dir=<path>            Config directory for AGENTS.md (default: ~/.tau)
                  --tau.sessions.dir=<path>          Directory for per-session JSON files (default: ~/.tau/sessions)
                  --tau.max-turns=<n>                Maximum agent loop turns per prompt (default: 0, unlimited)
                  --tau.command-timeout-seconds=<n>  Shell command timeout in seconds (default: 30)
                  --tau.max-output-chars=<n>         Maximum characters captured from shell output (default: 10000)
                  --tau.default-read-lines=<n>       Default lines returned by readFile (default: 500)
                  --tau.max-search-matches=<n>       Maximum matches returned by searchText (default: 100)

                Environment Variables:
                  ANTHROPIC_API_KEY                  API key for Anthropic models
                  OPENAI_API_KEY                     API key for default OpenAI models
                  TAU_MODEL                          Default startup model profile or Anthropic model ID
                  TAU_LOG_LEVEL                      Log level override (default: WARN)

                Configuration Files:
                  ~/.tau/config.yml                  User configuration (models, allowed roots, defaults)
                  ~/.tau/AGENTS.md                   Global instructions (merged with workspace AGENTS.md)

                Examples:
                  tau                                Start interactive REPL
                  tau "explain pom.xml"              Run a one-shot prompt
                  tau -f prompt.md                   Run a one-shot prompt loaded from a file
                  tau --tau.model=ollama-qwen        Start REPL with a configured model profile
                  tau -v                             Print version
                """;
    }
}
