# Security Policy

## Trust Model & Guardrails

Tau (`tau`) is a local terminal coding agent that runs with your user account privileges. Its built-in safety boundaries include:

- **Filesystem sandboxing:** All built-in file tools (`readFile`, `writeFile`, `editFile`, `listFiles`, `searchText`) resolve paths through `WorkspaceSandbox`, confining access to the active workspace root and any directories explicitly listed in `tau.allowed-roots`. Path traversal (`..`) and symlink escapes outside allowed roots are rejected.
- **Tool approval gating:** Tau defaults to `auto-approve` for fast local workflows and supports `/approval ask-always` to prompt `[y]es / [n]o / [a]lways (session)` with unified diff previews before mutating files or running shell commands (`writeFile`, `editFile`, `bash`, and MCP tools).
- **Credential isolation:** `OPENAI_API_KEY` is never sent to custom OpenAI-compatible `base-url` endpoints, and metadata-only token journals under `<sessions-dir>/usage/` never store prompt or response text.

## Reporting a Vulnerability

If you discover a security vulnerability (such as a sandbox escape, symlink bypass, credential leak, or unsafe command execution), please do **not** open a public GitHub issue.

Instead, report it privately using [GitHub Security Advisories](https://github.com/dashaun/tau-agent/security/advisories/new) on this repository. Include:

- A description of the issue and potential impact
- Minimal reproduction steps or a failing test case
- The version of Tau (`tau --version`) and Java runtime you used

Reports are acknowledged as promptly as possible, and fixes are coordinated before public disclosure.
