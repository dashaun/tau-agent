# AGENTS.md: Tau (`tau`)

## Project Overview

Tau (`tau`) is a terminal-based AI coding agent built with **Java 25 (LTS)**, **Spring Boot 4.2.0**, **Spring AI 2.1.0**, **Spring AI Agent 0.8.0**, **JLine 3**, and **GraalVM Native Image**. It integrates `dashaun/spring-ai-agents-md` with `ConfigDirAgentsMdResolver` to discover and inject both global (`~/.tau/AGENTS.md`) and workspace `AGENTS.md` instructions into `ChatClient` system prompts automatically.

## Architecture & Guardrails

- **Java 25** with Virtual Threads enabled (`spring.threads.virtual.enabled=true`).
- **Pure CLI** (`spring.main.web-application-type=none`); do not introduce web servers or Spring Shell.
- **Immediate CLI Flags:** `TauCliOptions.handleImmediateFlags` handles `-h`/`--help` and `-v`/`--version` before booting the Spring context so help and version commands exit instantly.
- **Terminal UI:**
  - `TauReplRunner` chooses full-screen mode (`TauFullScreenUi` + `FooterState`) on interactive terminals (>= 20x8) and falls back to classic line-mode (`TauLineReader`) on dumb/non-TTY terminals.
  - Multi-line bracketed paste compaction lives in `PasteStore` and is shared by both full-screen and classic modes.
  - Slash-command completion is shared through `SlashCommandCompletion.find` (classic `TauLineReader` wires it via `SlashCommandCompleter`; `TauFullScreenUi` consumes it on `Tab`/`Alt+Enter`): the first word completes slash commands, and the second word after `/model` completes the switchable model names from `ModelClientRegistry.availableModelNames()` plus `refresh`. When adding, renaming, or removing a slash command, keep `SlashCommandCompletion.SLASH_COMMANDS` in sync with `TauReplRunner.handleSlashCommand`.
  - Tool lifecycle rendering is decoupled through `ToolExecutionListener` (`ToolExecutionListener.inline(out)` for classic/one-shot mode; compact symbols + toggleable right-side pane in `TauFullScreenUi`).
- **Anthropic API Constraints:** Never configure `temperature`, `topP`, or `topK` in `application.yml` or `ChatOptions`. Current Anthropic API versions reject sampling parameters with HTTP 400.
- **Spring AI 2.1 Conventions:**
  - Use Spring AI 2.1's `SessionService` and `FileSessionRepository` (one JSON file per session under `tau.sessions.dir`, defaulting to `~/.tau/sessions`) rather than deprecated `ChatMemory`.
  - Automatic compaction defaults to a 70% context-window threshold (`tau.sessions.compaction.context-threshold-percent=70`) backed by `WindowCompactionStrategy` + `ChatModelSummarizer`, with fallback to `keep-last-turns=1` and intra-turn compaction for long single-turn tool loops. Optional `max-turns` and `max-tokens` triggers can also be enabled.
  - Spring AI Agent `GraphAgent` and `CheckpointFeature` orchestrate and resume model and tool steps. Preserve the existing session file format. Persist mutation intent and outcome before checkpointing the tool step so recovery can reuse results and identify uncertain outcomes.
  - Token journals under `<sessions-dir>/usage/` are metadata-only JSONL records (one record per model call). Keep journal records limited to usage metadata and never include prompt or response text.
  - Keep automatic internal tool execution disabled (`spring.ai.chat.client.tool-calling.enabled=false` and `AdvisorParams.toolCallingAdvisorAutoRegister(false)`) so `AgentLoopService` owns tool rendering, cancellation, live usage tracking, and approval gating (`auto-approve` by default, switchable to `ask-always` via `/approval ask-always`).
  - `tau.max-turns` defaults to `0` (unlimited tool turns per prompt).
  - Use Jackson 3 (`tools.jackson.databind.json.JsonMapper`) provided by Spring Boot 4.2.
- **Security:** Every file tool in `CodingTools` must resolve paths through `WorkspaceSandbox` so file access stays strictly confined to the workspace root and any explicitly configured `tau.allowed-roots`. Shell execution (`bash`) always runs in the workspace root.
- **Model Gateways & Auth:** OpenAI-compatible gateways under `tau.gateways.<name>` (`GatewayConfig` + `GatewayModelDiscovery`) discover models via `GET <base-url>/models`, enforce owner/model inclusion and exclusion rules (`include-owners`, `exclude-owners`, `include-models`, `exclude-models`), and support OAuth2 `client_credentials` (`OAuthClientConfig` + `OAuthTokenProvider`) wired into Spring AI 2.1 `OpenAiChatModel` through `BearerTokenCredential` so streaming requests never lose tokens across threads or fall back to `OPENAI_API_KEY`.
- **Native Image Readiness:** Register reflection and resource hints in `TauRuntimeHints` whenever adding new `@Tool` methods, record payloads, session DTOs, or classpath resources. `TauRuntimeHints` also scans OpenAI Java SDK Jackson models for `putAdditionalProperty` reflection hints.

## Build & Verification Commands

- Compile and run unit tests:
  ```shell
  ./mvnw clean test
  ```
- Run on JVM:
  ```shell
  ./mvnw spring-boot:run
  ```
- Build GraalVM Native Image (`target/tau`):
  ```shell
  ./mvnw -Pnative native:compile
  ```

## Code Style & Testing Expectations

- Prefer immutable Java 25 `record` types for configuration properties and structured tool results.
- Never leave TODO comments or stubbed methods.
- Add or update unit tests in `src/test/java/dev/tau/` when changing tools, sandboxing, CLI UI, session persistence, or agent loop behavior.
- JUnit 5 runs test classes concurrently (`src/test/resources/junit-platform.properties`). Annotate any test class that reads or mutates system properties (such as `user.home`) with `@ResourceLock(Resources.SYSTEM_PROPERTIES)` (using `ResourceAccessMode.READ` when read-only).
- Keep Spring Boot full-context tests consolidated in `TauApplicationTests`; keep unit test classes fast and free of duplicate coverage.
