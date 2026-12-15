<p align="center">
  <img src="docs/banner.svg" alt="Tau: Terminal AI Coding Agent for Java 25, Spring Boot 4.2, Spring AI 2.1, and GraalVM Native Image" width="100%">
</p>

<p align="center">
  <a href="https://github.com/dashaun/tau-agent/actions/workflows/ci.yml"><img src="https://github.com/dashaun/tau-agent/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://img.shields.io/badge/Java-25%20LTS-ED8B00?logo=openjdk&logoColor=white" alt="Java 25 LTS">
  <img src="https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F?logo=springboot&logoColor=white" alt="Spring Boot 4.2.0">
  <img src="https://img.shields.io/badge/Spring%20AI-2.1.0-6DB33F?logo=spring&logoColor=white" alt="Spring AI 2.1.0">
  <img src="https://img.shields.io/badge/GraalVM-Native%20Image-007396?logo=graalvm&logoColor=white" alt="GraalVM Native Image">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-blue.svg" alt="Apache 2.0 License"></a>
</p>

# Tau (`tau`): Terminal AI Coding Agent for Java 25 and Spring AI 2.1

**The short version:** Tau (`tau`) is a terminal-based AI coding agent written in pure Java 25, Spring Boot 4.2, Spring AI 2.1, and Spring AI Agent 0.8. It compiles to a standalone GraalVM Native Image binary, runs a full-screen JLine 3 terminal UI with token streaming, persists resumable sessions with automatic summarization compaction and durable checkpoints, connects to Anthropic, OpenAI-compatible endpoints, OAuth2 model gateways, and MCP servers, and automatically discovers global and workspace `AGENTS.md` files via [`dashaun/spring-ai-agents-md`](https://github.com/dashaun/spring-ai-agents-md).

<p align="center">
  <a href="#what-is-tau-and-how-does-it-work">Architecture</a> ·
  <a href="#how-do-i-install-and-run-tau">Quick Start</a> ·
  <a href="#how-do-i-configure-models-gateways-and-mcp-servers">Configuration</a> ·
  <a href="#mcp-servers-taumcp">MCP Servers</a> ·
  <a href="#repl-slash-commands">Slash Commands</a> ·
  <a href="#built-in-tools">Built-in Tools</a> ·
  <a href="#frequently-asked-questions">FAQ</a>
</p>

---

## What is Tau and how does it work?

Tau is a pure CLI coding agent (`spring.main.web-application-type=none`) built directly on Spring AI 2.1 and Spring AI Agent 0.8 primitives without web server overhead. Each user prompt executes inside a checkpointed `GraphAgent` loop that streams model output to a JLine 3 terminal interface, routes built-in and MCP tool calls through a workspace sandbox and optional human-in-the-loop approval gate, persists conversation history to JSON files via `SessionService`, and compacts long sessions with rolling summarization before context limits are hit.

```mermaid
flowchart LR
    TUI["JLine 3 Full-Screen TUI / Classic REPL"] --> Loop["AgentLoopService (GraphAgent + CheckpointFeature)"]
    Loop --> Agents["AgentsMdSystemAdvisor (~/.tau & workspace AGENTS.md)"]
    Loop --> Sessions["SessionService + FileSessionRepository + Compaction"]
    Loop --> Models["ModelClientRegistry (Anthropic, OpenAI, OAuth2 Gateways)"]
    Loop --> Gate["Tool Approval Gate + Diff Preview"]
    Gate --> Builtin["Sandboxed CodingTools & GitTools (WorkspaceSandbox)"]
    Gate --> MCP["McpToolRegistrar (stdio, Streamable HTTP, SSE)"]
```

### Spring AI 2.1 & Java 25 Component Map

| Capability | Implementation in Tau |
| :--- | :--- |
| Agent loop & durable turns | Spring AI Agent `GraphAgent`, `Graph`, `Node`, `CheckpointFeature`, `FileCheckpointStore` |
| Session history & compaction | Spring AI 2.1 `SessionService`, `SessionEventCodec`, `FileSessionRepository`, `WindowCompactionStrategy`, `ChatModelSummarizer` |
| `AGENTS.md` discovery & injection | `org.springaicommunity:spring-ai-starter-agents-md` (`AgentsMdSystemAdvisor` + `ConfigDirAgentsMdResolver`) |
| Multi-model & OAuth2 gateways | `AnthropicChatModel`, `OpenAiChatModel` (`BearerTokenCredential` + `OAuthTokenProvider` + `/v1/models` discovery) |
| External tools (MCP) | `spring-ai-mcp` (`SyncMcpToolCallbackProvider`, `JacksonMcpJsonMapper` on Jackson 3, `<server>_` prefixing) |
| Built-in coding & git tools | `@Tool` methods with Java 25 `record` payloads, `WorkspaceSandbox`, `.gitignore` matching, unified diffs |
| Terminal UI | JLine 3 (`jline-terminal-ffm` on Java 25), scrollable split panes, click-drag clipboard copy, classic TTY fallback |
| Native executable | GraalVM `native-maven-plugin`, `TauRuntimeHints`, JLine 3 FFM metadata |

## Key Features

- **Pure Java 25 + Spring Boot 4.2.0 + Spring AI 2.1.0:** Virtual Threads enabled (`spring.threads.virtual.enabled=true`) with zero web server overhead (`spring.main.web-application-type=none`).
- **Full-Screen JLine 3 Terminal UI (with Classic Fallback):**
  - Scrollable conversation viewport (mouse wheel/trackpad and keyboard navigation) that preserves your reading position while new output streams.
  - Click-and-drag text selection with automatic clipboard copy (respects split panes).
  - Toggleable right-hand **Tools pane** (`Ctrl+T` or `/tools`) for full tool arguments and results, while the main viewport keeps tool activity on a single compact symbol line (`●` read-only, `▶` mutating, `✗` declined/error).
  - Always-live pinned input box: type and queue follow-up prompts while the agent is working, complete slash commands, model names, and `@path` file mentions with `Tab`, send a queued prompt immediately (`Tab` or `Alt+Enter`), or cancel an in-flight turn (`Esc`).
  - Inline multi-line paste compaction (`[pasted N lines]` placeholder with atomic Backspace/Delete and automatic expansion on submit) and persistent command history (`~/.tau/history`).
  - Live status footer showing active model, context usage and percentage full, current working directory, session ID, approval mode, and an animated activity spinner while busy.
  - Automatically falls back to a classic line-mode REPL on dumb or non-interactive terminals (with `Tab` slash-command, model-name, and `@path` completion).
- **`AGENTS.md` Auto-Injection:** Integrates `org.springaicommunity:spring-ai-starter-agents-md` with `ConfigDirAgentsMdResolver` so global (`~/.tau/AGENTS.md`) and workspace `AGENTS.md` files are automatically discovered and injected into system prompts via `AgentsMdSystemAdvisor`.
- **Durable Turns:** Spring AI Agent checkpointing resumes interrupted turns with `/continue` and retains completed tool results.
- **Spring AI 2.1 Session Memory & Compaction:** Persists turn-aware conversation history with `SessionService` + `FileSessionRepository` (one JSON file per session under `~/.tau/sessions/`) and runs rolling recursive summarization compaction via `WindowCompactionStrategy` + `ChatModelSummarizer` (including intra-turn compaction for long tool-call loops).
- **Streaming, Diff Previews, and Configurable Tool Approval:**
  - Streams assistant tokens and `bash` tool output directly to the terminal as they arrive.
  - Defaults to `auto-approve` (all tools run without prompting); switch to `/approval ask-always` at any time to gate mutating/execution tools (`writeFile`, `editFile`, `bash`) behind `[y]es / [n]o / [a]lways (session)` with unified diff previews for file changes.
  - Sandboxes all file tools to the current working directory plus any explicitly configured `tau.allowed-roots` (rejecting path traversal and symlink escapes); shell commands always execute in the workspace root.
- **Inline `@path` Mentions & Read-Only Git Tools:** Mention `@path/to/file` or `@dir` directly in prompts to inline sandboxed file/directory context without an extra tool round-trip, alongside built-in read-only `gitStatus` and `gitDiff` tools and `.gitignore`-aware workspace listing/search.
- **MCP Client Support (`tau.mcp`):** Connect external Model Context Protocol servers over `stdio`, `streamable-http`, or legacy `sse`, exposing their tools with a `<server>_` prefix through the same approval gate.
- **Multi-Model Configuration (`~/.tau/config.yml`):** Auto-imports `~/.tau/config.yml` via `spring.config.import` so you can configure Anthropic models alongside any OpenAI API-compatible model (OpenAI, Ollama, LM Studio, OpenRouter, Groq, vLLM, DeepSeek, etc.) and switch mid-session with `/model`.
- **GraalVM Native Image Ready:** Configured with `native-maven-plugin`, `TauRuntimeHints`, and JLine 3 FFM native metadata to compile into a standalone `./target/tau` binary.

---

## How do I install and run Tau?

### Prerequisites

1. **Java 25** (for GraalVM Native Image compilation, use a Java 25 GraalVM or BellSoft Liberica NIK 25 distribution with `native-image` on `PATH`).
2. **API Key (Anthropic or OpenAI-compatible):**
   For the default Anthropic model (`claude-sonnet-4-6`):
   ```shell
   export ANTHROPIC_API_KEY="sk-ant-..."
   ```
   Optional: override the startup model (Anthropic model ID or any profile name from `~/.tau/config.yml`):
   ```shell
   export TAU_MODEL="claude-sonnet-4-6"
   ```
   Or configure OpenAI / local OpenAI-compatible models (Ollama, LM Studio, OpenRouter, Groq, vLLM, etc.) in `~/.tau/config.yml`. See [How do I configure models, gateways, and MCP servers?](#how-do-i-configure-models-gateways-and-mcp-servers).

   `pom.xml` resolves `org.springaicommunity:spring-ai-starter-agents-md:0.1.0` automatically from its public Maven repository, so no extra dependency setup is required.

### 1. Run on the JVM

Interactive REPL:
```shell
./mvnw spring-boot:run
```

One-shot prompt on the JVM:
```shell
./mvnw spring-boot:run -Dspring-boot.run.arguments="explain pom.xml"
```

### 2. Compile the GraalVM Native Image

Produces a standalone native executable at `target/tau`:
```shell
./mvnw -Pnative native:compile
```

### 3. Run the Native Binary

Interactive REPL:
```shell
./target/tau
./target/tau --session=<id-or-prefix>
./target/tau --tau.model=ollama-qwen
```

One-shot CLI execution:
```shell
./target/tau "explain pom.xml"
./target/tau -f prompt.md
./target/tau -f prompt.md "Keep the answer concise."
```

Version and CLI options (handled immediately before booting Spring):
```shell
./target/tau -v
./target/tau -h
```

### Release Versions

Tag a clean commit and push the tag to GitHub. For example, for the first release run:

```shell
git tag v0.1.0
git push origin v0.1.0
```

Rebuild the JAR or native executable to pick up the tag. Both `tau -v` and `tau --version` print `tau 0.1.0` on that clean commit. With local changes or on a later commit, they print `tau 0.1.1-SNAPSHOT`.

Maven uses the highest reachable `vX.Y.Z` or `X.Y.Z` tag for snapshots. Fetch tags and full history when building from a shallow clone. Without a reachable release tag or Git metadata, Tau uses the POM default of `0.1.0-SNAPSHOT`. The build writes the version into the executable and leaves Maven coordinates alone, so automated upgrade tools can edit `pom.xml` normally.

---

## CLI Options & Environment Variables

| Option / Variable | Description |
| :--- | :--- |
| `-h`, `--help` | Show CLI usage and exit immediately |
| `-v`, `--version` | Print `tau <version>` and exit immediately |
| `-f`, `--file <path>` | Load a one-shot prompt from a file (can be combined with extra prompt arguments) |
| `--session=<id>` / `--session <id>` | Resume a saved session by exact ID or unique prefix, or start a named session |
| `--tau.model=<name>` | Startup model profile or Anthropic model ID (default: `claude-sonnet-4-6` or `TAU_MODEL`) |
| `--tau.workspace-dir=<path>` | Workspace root directory (default: current working directory) |
| `--tau.allowed-roots=<paths>` | Comma-separated extra directories accessible to file tools |
| `--tau.config-dir=<path>` | Config directory for global `AGENTS.md` (default: `~/.tau`) |
| `--tau.sessions.dir=<path>` | Directory for per-session JSON files (default: `~/.tau/sessions`) |
| `--tau.max-turns=<n>` | Maximum agent loop turns per prompt (default: `0`, unlimited) |
| `--tau.command-timeout-seconds=<n>` | Shell command timeout in seconds (default: `30`) |
| `--tau.max-output-chars=<n>` | Maximum characters captured from shell output (default: `10000`) |
| `--tau.default-read-lines=<n>` | Default line window returned by `readFile` (default: `500`) |
| `--tau.max-search-matches=<n>` | Maximum matches returned by `searchText` (default: `100`) |
| `ANTHROPIC_API_KEY` | API key for Anthropic models |
| `OPENAI_API_KEY` | API key fallback for the default OpenAI cloud endpoint (`https://api.openai.com/v1`) |
| `TAU_MODEL` | Default startup model profile or Anthropic model ID |
| `TAU_LOG_LEVEL` | Root log level override (default: `WARN`) |

---

## How do I configure models, gateways, and MCP servers?

Tau automatically imports `~/.tau/config.yml` on startup via `spring.config.import: optional:file:${user.home}/.tau/config.yml`. If the file does not exist, Tau starts with its built-in Anthropic defaults.

### User Models (`tau.models`)

Define any number of OpenAI API-compatible models (or Anthropic aliases) under `tau.models`:

```yaml
tau:
  # Startup model: either a profile name from tau.models below or an Anthropic model ID
  model: claude-sonnet-4-6
  # Maximum tool-calling turns per prompt (0 = unlimited)
  max-turns: 0
  models:
    # Official OpenAI (provider defaults to openai; base-url defaults to https://api.openai.com/v1;
    # api-key falls back to OPENAI_API_KEY when omitted)
    gpt-4.1:
      max-completion-tokens: 8192

    # Local Ollama (no API key required when api-key is omitted on a custom base-url)
    ollama-qwen:
      base-url: http://localhost:11434/v1
      model: qwen2.5-coder:32b
      context-window: 131072

    # OpenRouter (supports custom HTTP headers and env var placeholders)
    openrouter-deepseek:
      base-url: https://openrouter.ai/api/v1
      api-key: ${OPENROUTER_API_KEY:}
      model: deepseek/deepseek-r1
      headers:
        HTTP-Referer: https://github.com/dashaun/tau-agent
        X-Title: tau

    # Groq
    groq-llama:
      base-url: https://api.groq.com/openai/v1
      api-key: ${GROQ_API_KEY:}
      model: llama-3.3-70b-versatile

    # Anthropic alias
    claude-opus:
      provider: anthropic
      model: claude-opus-4-6
```

Each entry under `tau.models.<name>` supports:
- `provider`: `openai` (default) or `anthropic`
- `model`: API model ID (defaults to `<name>` if omitted)
- `base-url`: OpenAI-compatible base URL including `/v1` when required by the server (defaults to `https://api.openai.com/v1`)
- `api-key`: API key or `${ENV_VAR:}` placeholder (falls back to `OPENAI_API_KEY` for the default OpenAI endpoint, or no-auth when omitted on custom endpoints)
- `gateway`: optional gateway name from `tau.gateways` (inherits `base-url`, `api-key`/`auth`, `headers`, `timeout-seconds`, and exclusion rules)
- `auth`: optional OAuth 2.0 `client_credentials` block (`token-url`, `client-id`, `client-secret`, `scope`, `refresh-buffer-seconds`)
- `max-tokens` / `max-completion-tokens`: optional token limits
- `organization-id`: optional OpenAI organization ID
- `headers`: optional map of custom HTTP headers
- `timeout-seconds`: optional HTTP request/streaming timeout in seconds (defaults to `600` seconds / 10 minutes)
- `context-window`: optional context window size in tokens used for footer context % and automatic compaction (when omitted, inferred from the model family: 200k Claude, 1M Claude 1M / Gemini / GPT-4.1, 400k GPT-5, 200k o1/o3/o4, 128k default OpenAI-compatible)

Switch between any configured model, discovered gateway model, or Anthropic model ID at any time using `/model <name>` (or run `/model` with no arguments to list all models, and `/model refresh` to re-query gateways).

### Model Gateways (`tau.gateways`)

Connect Tau to an OpenAI-compatible model gateway (such as AgentGateway or LiteLLM) under `tau.gateways.<name>` to automatically discover models from `GET <base-url>/models`, filter by owner or model ID, and authenticate with either a static `api-key` or auto-refreshing OAuth 2.0 `client_credentials`:

```yaml
tau:
  model: qwen3.8
  gateways:
    agentgateway:
      base-url: https://gateway.example.com/v1
      auth:
        token-url: https://auth.example.com/oauth2/token
        client-id: tau
        client-secret: ${TAU_GATEWAY_CLIENT_SECRET:}
        scope: models.invoke
      exclude-owners:
        - internal-bot
      models:
        "[deepseek-ai/DeepSeek-V4-Flash-Vision-Exp]":
          context-window: 1048576
  models:
    qwen3.8:
      gateway: agentgateway
      model: qwen3.8-27b
      context-window: 131072
```

Each entry under `tau.gateways.<name>` supports:
- `base-url`: OpenAI-compatible base URL including `/v1`
- `api-key`: optional static API key or Bearer token
- `auth`: optional OAuth 2.0 `client_credentials` block (`token-url`, `client-id`, `client-secret`, `scope`, `refresh-buffer-seconds`)
- `discover-models`: query `GET <base-url>/models` automatically (default: `true`)
- `include-owners` / `exclude-owners`: optional lists of `owned_by` values (exact or `*` glob) to allow or exclude
- `include-models` / `exclude-models`: optional lists of model IDs (exact or `*` glob) to allow or exclude
- `models`: optional map of per-model overrides (`context-window`, `max-tokens`, `max-completion-tokens`, `timeout-seconds`, `headers`); bracket-quote keys containing dots (for example `"[qwen3.8-27b]"`)
- `headers`, `timeout-seconds`, `max-tokens`, `max-completion-tokens`, `organization-id`: shared defaults for models routed through the gateway

Excluded models are omitted from `/model` and blocked if requested via `/model <name>`, `--tau.model=<name>`, or a `tau.models` alias referencing the gateway.

### Additional Allowed Roots (`tau.allowed-roots`)

By default, file tools (`readFile`, `writeFile`, `editFile`, `listFiles`, `searchText`) are confined to the current working directory. To grant read/write access to additional directories outside the workspace (such as a shared notes directory), list them under `tau.allowed-roots` in `~/.tau/config.yml`:

```yaml
tau:
  allowed-roots:
    - ~/Documents/Shared Notes
```

Leading `~` expands to `user.home`. Path traversal and symlink escapes outside the workspace root and configured allowed roots remain blocked, and `bash` still executes in the workspace root.

### MCP Servers (`tau.mcp`)

Register external Model Context Protocol servers under `tau.mcp.servers` in `~/.tau/config.yml`. Tools are exposed with a `<server>_` prefix and pass through the same approval policy as built-in tools. Connection failures log a warning and leave the rest of Tau usable.

```yaml
tau:
  mcp:
    enabled: true
    servers:
      filesystem:
        command: npx
        args: ["-y", "@modelcontextprotocol/server-filesystem", "/tmp"]
      remote:
        url: http://localhost:8080/mcp
        request-timeout: 60s
```

Supported transports are `stdio` (auto-detected when `command` is set), `streamable-http` (default when `url` is set), and `sse` (explicit `transport: sse` for legacy HTTP+SSE servers).

### Global `AGENTS.md` (`~/.tau/AGENTS.md`)

If `~/.tau/AGENTS.md` (or `<tau.config-dir>/AGENTS.md`) exists, including as a symlink, Tau automatically loads it as the broadest-scope instruction file ahead of any workspace `AGENTS.md` files. When instructions conflict, closer workspace `AGENTS.md` files take precedence.

### Sessions, Checkpoints, and Compaction (`tau.sessions`)

Each session is stored as a single JSON file under `~/.tau/sessions/<sessionId>.json` (configurable via `tau.sessions.dir`). Sessions start fresh by default and can be listed with `/sessions`, resumed with `/resume <id-or-prefix>` or `--session=<id>` (replaying active conversation history in full-screen mode), and manually compacted with `/compact [keep-turns]`.

Spring AI Agent 0.8.0 saves an in-progress turn under `<sessions-dir>/checkpoints/`. After an interruption, reopen the session in its original workspace and enter `/continue`. In one-shot mode, run `tau --session=<id> /continue`. Completed mutating tool results are reused. If Tau stops during a mutation and its outcome is unknown, the model receives that status so it can check the workspace before retrying. An explicit cancellation ends the turn.

Tau also writes one metadata-only JSONL record per model call with provider-reported usage under `<sessions-dir>/usage/<sessionId>.jsonl`. Each record captures the timestamp, operation (`chat` or `compaction`), provider, model ID, input/output and cache token counts, and tool-call count, without storing prompt or response text.

Automatic compaction uses Spring AI 2.1's `WindowCompactionStrategy` backed by `ChatModelSummarizer`. By default, compaction triggers when live context usage reaches `70%` of the active model's context window (falling back to keeping the latest turn or compacting within a single long tool-call turn when needed), while preserving full raw history in the session file:

```yaml
tau:
  sessions:
    dir: ~/.tau/sessions
    compaction:
      enabled: true
      context-threshold-percent: 70  # Auto-compact when context reaches this % of model context window (0 disables)
      max-turns: 0                   # Optional TurnCountTrigger threshold (>0 enables)
      keep-last-turns: 6             # WindowCompactionStrategy recent turn window
      max-tokens: 0                  # Optional TokenCountTrigger threshold (>0 enables)
      overlap-size: 2                # Continuity overlap events passed to ChatModelSummarizer
      model: ""                      # Optional model profile/ID; blank uses the active session's model
```

---

## REPL Slash Commands

| Command | Description |
| :--- | :--- |
| `/help` | Show available commands and tool safety policy |
| `/tools [open\|close\|clear]` | Toggle, open, hide, or clear the right-side tool activity pane in full-screen mode (shortcut: `Ctrl+T`) |
| `/sessions` | List saved sessions from the file-based session directory |
| `/resume <id>` | Resume a saved session by exact ID or unique prefix |
| `/continue` | Continue an interrupted turn from its latest checkpoint |
| `/compact [n]` | Run recursive summarization compaction now (optionally keeping last `n` turns) |
| `/clear` | Delete the active Spring AI session and start a fresh one |
| `/agents` | Show detected `AGENTS.md` file(s) and resolution status |
| `/model [name\|refresh]` | List configured and discovered gateway models, refresh gateways, or switch the active model (e.g. `/model ollama-qwen`, `/model refresh`) |
| `/approval [mode]` | Show or change tool approval mode: `auto-approve` (default) or `ask-always` (prompt before mutating/shell tools and clear session allowances) |
| `/exit` (or `/quit`) | Exit `tau` |

## Full-Screen Keyboard Shortcuts

| Key / Gesture | Action |
| :--- | :--- |
| `Ctrl+T` | Toggle the right-side Tools pane |
| `Esc` | Cancel an in-flight turn (or cancel an approval prompt) |
| `Tab` / `Alt+Enter` | Complete the slash command, `/model` argument, or `@path` file mention under the cursor (repeat `Tab` to cycle candidates). With no completion: submit the current prompt when idle; while the agent is working, enqueue the current input, cancel the current turn, and send the next queued prompt immediately |
| `PageUp` / `PageDown` | Scroll the conversation viewport by page |
| `Shift+Up` / `Shift+Down` | Scroll the conversation viewport by one line (`Alt+Up` / `Alt+Down` scrolls by 3 lines) |
| `Shift+Home` / `Shift+End` | Jump to the top or bottom of the conversation viewport |
| `Alt+PageUp` / `Alt+PageDown` | Scroll the right-side Tools pane by page |
| Mouse wheel / trackpad | Scroll whichever pane the cursor is over |
| Click and drag | Highlight text in a pane and copy it to the clipboard on release |
| `Up` / `Down` | Navigate command history |
| `Ctrl+L` | Redraw the screen |
| `Ctrl+D` | Exit `tau` (when input is empty) or forward-delete |

## Built-in Tools

| Tool | Approval Policy (`ask-always` mode) | Description |
| :--- | :--- | :--- |
| `readFile` | Auto-approved | Read a file with 1-based line numbers (defaults to lines 1-500) |
| `listFiles` | Auto-approved | Walk workspace tree honoring `.gitignore` (plus optional glob filter) |
| `searchText` | Auto-approved | Search workspace files by regex or literal text honoring `.gitignore` (`file:line: content`, max 100 matches) |
| `gitStatus` | Auto-approved | Show branch and porcelain status of staged, unstaged, and untracked changes |
| `gitDiff` | Auto-approved | Show a unified diff of unstaged or staged workspace changes |
| `writeFile` | Prompt (`y/n/a`) | Create or overwrite a file (auto-creating parent directories) with diff preview |
| `editFile` | Prompt (`y/n/a`) | Exact unique string replacement in a file with diff preview |
| `bash` | Prompt (`y/n/a`) | Execute a shell command in `cwd` with live output streaming (30s timeout, 10,000-char output cap) |

---

## Testing

```shell
./mvnw clean test
```

JUnit 5 runs test classes concurrently (`src/test/resources/junit-platform.properties`) with `@ResourceLock` isolation for tests that read or modify system properties.

---

## Frequently Asked Questions

### Does Tau work with local LLMs like Ollama, LM Studio, or vLLM?

Yes. Any server that exposes an OpenAI-compatible `/v1` API (including Ollama, LM Studio, vLLM, LiteLLM, AgentGateway, OpenRouter, and Groq) can be added under `tau.models` or discovered automatically under `tau.gateways` in `~/.tau/config.yml`. When `api-key` is omitted on a custom `base-url`, Tau connects without authentication and never leaks `OPENAI_API_KEY` to third-party or local endpoints.

### How does Tau use Spring AI 2.1 sessions, compaction, and durable checkpoints?

Tau stores each conversation as a single JSON file under `~/.tau/sessions/` through a custom `FileSessionRepository` implementing Spring AI 2.1's `SessionRepository` and `SessionEventCodec`. Automatic compaction runs `WindowCompactionStrategy` and `ChatModelSummarizer` when context usage reaches 70% (with an intra-turn fallback for long tool-call loops), while Spring AI Agent 0.8's `GraphAgent` and `CheckpointFeature` persist turn checkpoints so interrupted runs resume safely via `/continue`.

### How does Tau sandbox file access and shell commands?

Every built-in file tool resolves paths through `WorkspaceSandbox`, which canonicalizes symlink chains and rejects path traversal (`..`) or symlink escapes outside the workspace root and any configured `tau.allowed-roots`. Shell commands executed through `bash` always run in the workspace root, and switching to `/approval ask-always` prompts before every file write, file edit, shell command, or MCP tool call with unified diff previews.

### How does Tau discover and inject `AGENTS.md` instructions?

Tau integrates `org.springaicommunity:spring-ai-starter-agents-md` with `ConfigDirAgentsMdResolver` so `~/.tau/AGENTS.md` (including symlinks) is loaded as the broadest-scope rule file ahead of workspace and subdirectory `AGENTS.md` files. As the agent reads or edits files in subdirectories, `AgentsMdSystemAdvisor` dynamically resolves the most specific instructions for the active target path.

### Why compile a Spring Boot coding agent with GraalVM Native Image?

Compiling Tau with `./mvnw -Pnative native:compile` produces a single self-contained binary (`target/tau`) with instant CLI startup (`tau -v` and `tau -h` also exit before booting Spring) and low memory footprint, while still using full Spring Boot 4.2 auto-configuration, Spring AI 2.1, JLine 3 FFM terminal support, and MCP clients.

---

## Contributing, Security & License

- **Contributing:** See [CONTRIBUTING.md](CONTRIBUTING.md) and [AGENTS.md](AGENTS.md) for local setup, architecture guardrails, and PR guidelines.
- **Security:** See [SECURITY.md](SECURITY.md) for Tau's trust model and private vulnerability reporting.
- **License:** Apache License 2.0. See [LICENSE](LICENSE).
