# Contributing to Tau

Thank you for your interest in contributing to Tau (`tau`).

## Prerequisites

- **Java 25** (for GraalVM Native Image builds, use a Java 25 GraalVM or BellSoft Liberica NIK 25 distribution with `native-image` on `PATH`).
- **Git** (Maven stamps the CLI version from reachable release tags via `.mvn/BuildVersion.java`).

## Local Development

Run the full test suite:

```shell
./mvnw clean test
```

Run Tau interactively on the JVM:

```shell
./mvnw spring-boot:run
```

Build the GraalVM Native Image binary (`target/tau`):

```shell
./mvnw -Pnative native:compile
```

## Architecture & Code Guidelines

See [AGENTS.md](AGENTS.md) for the full architecture guardrails. Key rules to keep in mind before opening a pull request:

- **Pure CLI:** Keep `spring.main.web-application-type=none`; do not add web servers or Spring Shell.
- **Immutable configuration & tool payloads:** Prefer Java 25 `record` types for configuration properties and `@Tool` return values.
- **Anthropic API constraints:** Never set `temperature`, `topP`, or `topK` on default Anthropic options or in `application.yml`.
- **Workspace sandboxing:** All file tools must resolve paths through `WorkspaceSandbox`. Shell commands always execute in the workspace root.
- **Native Image readiness:** Register reflection and resource hints in `TauRuntimeHints` whenever adding new `@Tool` methods, record payloads, session DTOs, or classpath resources.
- **Concurrent tests:** JUnit 5 runs test classes in parallel (`src/test/resources/junit-platform.properties`). Annotate any test that reads or mutates system properties (such as `user.home`) with `@ResourceLock(Resources.SYSTEM_PROPERTIES)`.
- **Slash commands:** Keep `SlashCommandCompletion.SLASH_COMMANDS` in sync with `TauReplRunner.handleSlashCommand`.
- **Clean compilation:** Verify `./mvnw clean test -Dmaven.compiler.showDeprecation=true` passes with zero warnings.

## Pull Requests

1. Fork the repository and create a topic branch from `main`.
2. Add or update unit tests in `src/test/java/dev/tau/` covering your changes.
3. Run `./mvnw clean test` and ensure all tests pass cleanly.
4. Keep PRs focused and explain the motivation in the PR description.
