# Arbiter

**Local-first Multi-Agent Workspace & Conflict Arbiter** for parallel AI coding agents (`Claude Code`, `Cursor`, `Gemini CLI`, `Codex`) — built with **Java 25 Virtual Threads**, **Spring Boot 4.2.1**, and embedded **SQLite WAL**.

<p align="center">
  <img src="docs/media/arbiter-demo.gif" alt="Arbiter Control Room workflow demo" width="880" />
</p>
<p align="center">
  <em>Worktree isolation, 3-tier semantic conflict detection, redacted secret firewall, and O(log N) speculative merge bisection running locally on Java 25.</em>
</p>

When multiple autonomous coding agents edit a repository concurrently, naive shared checkouts suffer dirty working-tree corruption, silent semantic breakage across files, leaked credentials, infinite `A -> B -> A` edit loops, and broken partial merges. **Arbiter** runs a deterministic local control plane that isolates every agent in its own Git worktree, detects line-level and cross-file semantic collisions in real time, enforces YAML policy & secret-redaction guardrails over MCP and Git hooks, isolates broken branches via speculative O(log N) merge bisection, and seals every action into a SHA-256 hash-chained audit ledger.

- **Zero LLM API Keys Required:** Works 100% locally offline with built-in multi-agent conflict, policy, and merge-bisection simulators.
- **Zero External Build Toolchains or CDNs:** Single Spring Boot JAR embeds the daemon, fast-path CLI, native MCP server, and XSS-safe ES-module Control Room UI.
- **Verified Engineering Baseline:** `140` passing JUnit 5 tests (`62` test classes, `139` main Java classes across `15` packages), hardened for Windows paths, concurrency races, YAML bombs, multi-secret redaction, and offline UI hygiene.

---

## Architecture

```mermaid
flowchart LR
    Agents["AI Coding Agents (Claude Code / Cursor / Gemini CLI)"] -->|"POST /mcp (JSON-RPC 2.0)"| McpLayer["Native MCP Server (9 Tools, 7 Resources)"]
    Agents -->|"git commit / git push"| HookLayer["Worktree-Safe Git Hooks"]

    subgraph Daemon["Arbiter Control Plane (Java 25 Virtual Threads + Spring Boot 4.2.1)"]
        Worktrees["Git Worktree Manager + Ref Snapshots"]
        Semantic["3-Tier Conflict Engine (Line Hunk, Same Symbol, Signature Drift)"]
        Firewall["YAML Policy, Secret Firewall & Edit Loop Breaker"]
        MergeQueue["Speculative Merge Queue (git merge-tree + Binary Bisection)"]
        Audit["SHA-256 Hash-Chained Audit Ledger + Incident Reports"]
        Sqlite[("SQLite WAL (.arbiter/arbiter.db)")]
    end

    McpLayer --> Firewall
    McpLayer --> Semantic
    McpLayer --> MergeQueue
    HookLayer --> Firewall
    Worktrees --> Semantic
    Semantic --> Firewall
    Firewall --> Audit
    MergeQueue --> Audit
    Audit --> Sqlite

    Daemon -->|"GET /api/events/stream (SSE)"| WebUI["Live Control Room UI (http://127.0.0.1:8080)"]
    Dev["Developer Terminal"] -->|"Fast-Path HTTP Client (No Spring Boot)"| Cli["arbiter CLI (scripts/arbiter.cmd | scripts/arbiter)"]
    Cli --> Daemon
```

See [DECISIONS.md](DECISIONS.md) for architecture decision records covering Git worktree ref snapshots, SQLite WAL serialization, `git merge-tree` binary bisection, custom lexing vs compiler ASTs, and SHA-256 audit verification.

---

## 30-Second Quickstart

**Prerequisites:** JDK 25 (`25.0.2` tested) and Git `2.38+` (for `git merge-tree --write-tree`).

### 1. Build the Single Executable JAR

Windows (`cmd`):
```cmd
set JAVA_HOME=C:\Program Files\Java\jdk-25.0.2
set PATH=%JAVA_HOME%\bin;%PATH%
mvnw.cmd package -DskipTests
```

macOS / Linux (`sh`):
```sh
./mvnw package -DskipTests
```

### 2. Start the Arbiter Daemon & Open the Control Room

Windows (`cmd`):
```cmd
scripts\arbiter.cmd serve
```

macOS / Linux (`sh`):
```sh
./scripts/arbiter serve
```

Open **`http://127.0.0.1:8080`** in your browser. You can also run via Docker:
```sh
docker build -t arbiter:local .
docker run --rm -p 8080:8080 arbiter:local
```

### 3. Trigger a Live Multi-Agent Scenario

Click **`Merge Bisection (4 Agents)`** in the Control Room demo bar (or trigger `Line Conflict`, `Semantic Drift`, `Policy & Secret`), **or** run it from the fast-path CLI in a second terminal:

```cmd
scripts\arbiter.cmd demo start --scenario merge
scripts\arbiter.cmd audit verify
scripts\arbiter.cmd report --format markdown --limit 25
scripts\arbiter.cmd demo reset
```

---

## Core Capabilities

| Subsystem | What It Does | Key Endpoints / Mechanics |
|---|---|---|
| **Worktree Isolation & Snapshots** | Isolates each agent in `.arbiter/worktrees/<agentId>` (`arbiter/<agentId>`) with non-destructive commit-tree checkpoints (`refs/arbiter/snapshots/...`) before rollbacks. | `/api/agents`, `/api/agents/{id}/snapshots` |
| **3-Tier Semantic Conflict Engine** | Detects overlapping hunks (`LINE_HUNK`), edits to the same method/function (`SAME_SYMBOL`), and cross-file broken call arity (`SIGNATURE_DRIFT`) across Java, TS/JS, Python, and C++ using a comment/string-aware scanner. | `/api/leases`, `/api/conflicts`, `/api/symbols` |
| **Policy & Secret Firewall** | Enforces `arbiter.yml` rules: protected paths, per-agent/per-file diff budgets, Shannon-entropy + regex credential redaction, and `A -> B -> A` edit-loop auto-freeze. Zero raw secrets ever hit SQLite, logs, or events. | `/api/policies`, `/api/violations`, `PRE_COMMIT` / `PRE_PUSH` hooks |
| **Speculative Merge Queue** | Preflights candidate branches via zero-mutation `git merge-tree --write-tree`, verifies batches in isolated ephemeral sandbox worktrees, and runs O(log N) binary bisection to blame single culprits or pairwise interaction failures. | `/api/merge-queue/preflight`, `/api/merge-queue/run` |
| **Tamper-Evident Audit & Telemetry** | Chains every control-plane receipt in SQLite using SHA-256 (`GENESIS` root), verifies chain continuity + digest integrity, computes `0–100` agent reliability scorecards, and exports Markdown/JSON incident post-mortems. | `/api/audit/verify`, `/api/metrics`, `/api/reports/incident` |
| **Live SSE Control Room UI** | Dark-mode precision web UI over `GET /api/events/stream` with live KPI strip, SSE filter chips, agent freeze/resume/complete actions, conflict/policy triage, visual bisection timeline, audit integrity banner, and keyboard shortcuts (`1`–`4`, `r`, `Esc`, `?`). | `/`, `/api/events/stream` |

---

## Fast-Path Developer CLI (`arbiter`)

Client commands detect and bypass Spring Boot startup cleanly via `ArbiterCli`, talking directly to the running daemon (`ARBITER_URL` env var or `--url`, default `http://127.0.0.1:8080`).

### Global Options & Exit Codes

- **Global flags:** `--url <url>`, `--json`, `--no-color`, `-h` / `--help`, `--version`
- **Exit codes:** `0` Success (`OK`) · `1` Command/Policy/Tamper Error (`ERROR`) · `2` Invalid CLI Usage (`USAGE`) · `3` Daemon Unreachable (`UNREACHABLE`)

### Command Reference

| Command | Subcommands / Usage | Purpose |
|---|---|---|
| `status` | `arbiter status [--repo <path>]` | Daemon health, active/frozen agents, open conflicts, and open violations |
| `doctor` | `arbiter doctor [--repo <path>]` | Verifies Java 25, Git 2.38+ `merge-tree`, daemon health, audit chain, `arbiter.yml`, and hooks |
| `init` | `arbiter init [--repo <path>] [--install-hooks] [--force]` | Scaffolds a default `arbiter.yml` in a Git repository and optionally installs hooks |
| `agents` | `arbiter agents list\|create\|freeze\|resume\|complete\|delete` | Manages isolated agent worktrees and cooperative virtual-thread execution state |
| `conflicts` | `arbiter conflicts list [--status OPEN\|RESOLVED]`, `resolve <id> [--strategy ...]` | Inspects and resolves `LINE_HUNK`, `SAME_SYMBOL`, and `SIGNATURE_DRIFT` collisions |
| `violations` | `arbiter violations list`, `dismiss <id>`, `rollback <id>` | Reviews redacted policy/secret findings or rolls back an offending file cleanly |
| `hooks` | `arbiter hooks install\|uninstall\|status [--repo <path>] [--fail-open]` | Installs worktree-safe `pre-commit` & `pre-push` hooks with `.arbiter-backup` chaining |
| `merge` | `arbiter merge list\|enqueue\|cancel\|preflight\|run\|runs\|run-detail` | Drives `merge-tree` preflight, speculative batch runs, and bisection blame details |
| `audit` | `arbiter audit list [--agent <id>] [--action <ACTION>]`, `verify` | Queries hash-chained audit receipts or verifies SHA-256 ledger integrity |
| `metrics` | `arbiter metrics [--repo <path>]` | Displays `0–100` agent reliability scorecards and queue/policy telemetry |
| `report` | `arbiter report [--format markdown\|json] [--limit <n>] [--out <file>]` | Generates or saves an incident post-mortem report |
| `mcp` | `arbiter mcp config` | Prints ready-to-paste MCP client snippets for Claude Code, Cursor, and Gemini CLI |
| `demo` | `arbiter demo start [--scenario line\|semantic\|policy\|merge]`, `reset` | Runs or resets zero-API-key multi-agent demonstrations |

---

## Native MCP Server Integration

Arbiter exposes a dependency-free JSON-RPC 2.0 MCP server over Streamable HTTP at **`POST /mcp`** (with strict localhost `Origin` validation). Fetch live client configs via `GET /api/mcp/config` or `scripts\arbiter.cmd mcp config`:

```json
{
  "mcpServers": {
    "arbiter": {
      "type": "http",
      "url": "http://127.0.0.1:8080/mcp"
    }
  }
}
```

Or register directly in Claude Code:
```sh
claude mcp add --transport http arbiter http://127.0.0.1:8080/mcp
```

<details>
<summary>MCP Tools (9) &amp; Read-Only Resources (7)</summary>

| MCP Tool | Purpose |
|---|---|
| `arbiter_list_agents` | Lists registered agents, worktrees, statuses, and open violation counts |
| `arbiter_check_conflicts` | Returns active `OPEN` line and semantic collisions filtered by agent or repo |
| `arbiter_check_policy` | Runs `arbiter.yml` path/budget and redacted secret preflight on proposed edits |
| `arbiter_get_symbol_impact` | Computes cross-file call-site blast radius and active symbol leases before refactoring |
| `arbiter_create_snapshot` | Saves a non-destructive Git-ref checkpoint under `refs/arbiter/snapshots/...` |
| `arbiter_scan_now` | Triggers an immediate worktree rescan across active agent lanes |
| `arbiter_enqueue_merge` | Enqueues a validated agent branch into the speculative merge queue |
| `arbiter_merge_queue_status` | Returns active queue entries and recent bisection blame details (`errorTail`) |
| `arbiter_verify_audit_chain` | Verifies the SHA-256 hash chain and returns verification status + head hash |

**Read-Only Resources (`resources/read`):** `arbiter://status`, `arbiter://leases`, `arbiter://policies`, `arbiter://violations`, `arbiter://merge-queue`, `arbiter://audit`, `arbiter://metrics`.

</details>

---

## Policy Configuration (`arbiter.yml`)

Scaffold `arbiter.yml` with `scripts\arbiter.cmd init --repo <path>` (or rely on safe built-in defaults):

```yaml
protectedPaths:
  - ".env"
  - ".env.*"
  - "arbiter.yml"
  - ".arbiter.yml"
  - "**/*.pem"
  - "**/*.key"
  - "**/id_rsa*"
  - "pom.xml"
  - "**/migrations/**"
protectedPathAction: FREEZE

maxFilesPerAgent: 25
maxChangedLinesPerAgent: 800
maxChangedLinesPerFile: 400
diffBudgetAction: FREEZE

secretFirewallEnabled: true
minEntropyThreshold: 4.2
minSecretTokenLength: 20
secretAllowlistPatterns: []
secretAction: FREEZE

loopBreakerEnabled: true
loopWindowSeconds: 120
maxOscillations: 2
maxRapidEditsSameFile: 8
loopAction: FREEZE

mergeQueue:
  verifyCommand: "mvn test"
  verifyTimeoutSeconds: 120
  maxBatchSize: 8
  requireCleanPolicies: true
```

---

## Verification & Development

Run the complete unit and integration test suite (`140` tests across `62` test classes):

```cmd
set JAVA_HOME=C:\Program Files\Java\jdk-25.0.2
set PATH=%JAVA_HOME%\bin;%PATH%
mvnw.cmd test
```

On macOS / Linux:
```sh
./mvnw test
```

Every pull request and push to `main` runs GitHub Actions CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) on Temurin JDK 25, validating `scripts/arbiter`, running `./mvnw test`, and packaging the executable JAR.
