<div align="center">

# Arbiter

**Local-first Control Plane for Parallel AI Coding Agents**

[![CI](https://github.com/dpr2106/arbiter/actions/workflows/ci.yml/badge.svg)](https://github.com/dpr2106/arbiter/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/dpr2106/arbiter?color=10B981&label=Release)](https://github.com/dpr2106/arbiter/releases/latest)
[![Java 25](https://img.shields.io/badge/Java-25%20Virtual%20Threads-3B82F6)](#architecture)
[![Tests](https://img.shields.io/badge/Tests-143%20Passing-10B981)](#verification--development)
[![License: MIT](https://img.shields.io/badge/License-MIT-E6EDF3.svg)](LICENSE)

<br />

<img src="docs/media/arbiter-demo.gif" alt="Arbiter Control Room workflow demo" width="760" />
<br />
<sub><em>Worktree isolation, 3-tier semantic conflict detection, redacted secret firewall, and O(log N) speculative merge bisection on Java 25.</em></sub>

</div>

---

When multiple AI coding agents (`Claude Code`, `Cursor`, `Gemini CLI`, `Codex`) edit the same repository concurrently, shared checkouts suffer dirty working-tree overwrites, cross-file signature drift, leaked credentials, infinite `A -> B -> A` edit loops, and broken partial merges. **Arbiter** coordinates them locally with zero API keys and zero external infrastructure:

- **Zero-Copy Worktree Isolation:** Spawns dedicated Git worktrees under `.arbiter/worktrees/<agentId>` with non-destructive commit-tree snapshots (`refs/arbiter/snapshots/...`) prior to any rollback.
- **3-Tier Semantic & Policy Firewall:** Detects `LINE_HUNK`, `SAME_SYMBOL`, and cross-file `SIGNATURE_DRIFT` across **Java, TypeScript/JavaScript, Python, and C++**, enforces YAML budgets/globs, redacts secrets via Shannon entropy, and auto-freezes edit loops over MCP and Git hooks.
- **Speculative Merge Bisection & Tamper-Evident Audit:** Preflights merges cleanly via `git merge-tree --write-tree`, isolates broken branches or pairwise interactions in O(log N) steps, and seals every event in a SHA-256 hash-chained SQLite WAL ledger.

---

## Live Control Room & CLI

Built with zero CDNs and XSS-safe ES modules served straight from the JAR (`http://127.0.0.1:8080`):

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/media/control-room-overview.png" alt="Arbiter Overview and Live SSE Stream" />
      <br />
      <sub><strong>Overview &amp; Live SSE Stream</strong> — Isolated agent worktrees, reliability bars, and real-time events</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/media/control-room-merge.png" alt="Arbiter Speculative Merge Queue and Bisection Timeline" />
      <br />
      <sub><strong>Speculative Merge Bisection</strong> — Binary split pinpointing <code>agent-gamma</code> while merging clean branches</sub>
    </td>
  </tr>
</table>

<details>
<summary>Inspect <strong>SHA-256 Audit Chain &amp; Scorecards UI</strong> + real <code>arbiter</code> CLI output</summary>

<p align="center">
  <img src="docs/media/control-room-audit.png" alt="Arbiter SHA-256 Audit Ledger and Agent Reliability Scorecards" width="840" />
</p>

```text
$ arbiter status
Arbiter Control-Plane Status
  Daemon:                [UP] @ http://127.0.0.1:8080
  Runtime:               Java 25.0.2 (virtualThread=true)
  Agents:                0 active, 0 frozen, 4 completed
  Open Conflicts:        0 line hunk, 0 semantic
  Policy Firewall:       0 open / 0 total (secretsBlocked=0, autoFreezes=0)
  Merge Queue:           0 queued, 1 runs (merged=3, blamed=1)
  Audit Chain:           [VALID] (14/14, head=55c60d4044f3...)

$ arbiter audit verify
Audit Chain Verification
  Integrity Verdict:     [VALID]
  Verified Entries:      14 / 14
  Head Hash:             55c60d4044f3b9d9dd817031efc0d155a09cb105cba64e122531449124bd1de8
```

</details>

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
    Dev["Developer Terminal"] -->|"Fast-Path HTTP Client (No Spring Boot)"| Cli["arbiter CLI (scripts/arbiter | scripts/arbiter.cmd)"]
    Cli --> Daemon
```

See [DECISIONS.md](DECISIONS.md) for architecture decision records covering Git worktree ref snapshots, SQLite WAL serialization, `git merge-tree` binary bisection, custom lexing vs compiler ASTs, and SHA-256 audit verification.

---

## 30-Second Quickstart

**Prerequisite:** Git `2.38+` (for `git merge-tree --write-tree`). Portable release archives bundle a trimmed Java 25 runtime via `jlink` — **no separate JDK installation required**.

### Option 1: One-Line Portable Install (Zero External Java Needed)

**macOS / Linux:**

```sh
curl -fsSL https://raw.githubusercontent.com/dpr2106/arbiter/main/scripts/install.sh | sh
```

**Windows (PowerShell):**

```powershell
irm https://raw.githubusercontent.com/dpr2106/arbiter/main/scripts/install.ps1 | iex
```

Start the daemon and wire **Claude Code, Codex, Cursor, Gemini CLI, Git hooks, and `arbiter.yml`** in one command:

```sh
arbiter serve
# In your repository:
arbiter init --all
arbiter doctor
```

Open **`http://127.0.0.1:8080`** and click **`Merge Bisection (4 Agents)`** in the demo bar (zero API keys required).

### Option 2: Run with Docker

```sh
docker build -t arbiter:local .
docker run --rm -p 8080:8080 arbiter:local
```

### Option 3: Build & Run from Source (JDK 25+)

```sh
# macOS / Linux
./mvnw package -DskipTests
./scripts/arbiter serve
```

```cmd
:: Windows (cmd with JDK 25)
mvnw.cmd package -DskipTests
scripts\arbiter.cmd serve
```

Trigger the 4-agent merge bisection scenario from a second terminal:

```sh
./scripts/arbiter demo start --scenario merge   # or scripts\arbiter.cmd on Windows
./scripts/arbiter audit verify
./scripts/arbiter report --format markdown --limit 25
./scripts/arbiter demo reset
```

---

## Core Capabilities

| Subsystem | What It Does | Key Endpoints / Mechanics |
|---|---|---|
| **Worktree Isolation & Snapshots** | Isolates each agent in `.arbiter/worktrees/<agentId>` (`arbiter/<agentId>`) with non-destructive commit-tree checkpoints (`refs/arbiter/snapshots/...`) before rollbacks. | `/api/agents`, `/api/agents/{id}/snapshots` |
| **3-Tier Semantic Conflict Engine** | Detects overlapping hunks (`LINE_HUNK`), edits to the same method/function (`SAME_SYMBOL`), and cross-file broken call arity (`SIGNATURE_DRIFT`) across Java, TS/JS, Python, and C++ using a comment/string-aware scanner. | `/api/leases`, `/api/conflicts`, `/api/symbols` |
| **Policy & Pre-Write Secret Firewall** | Enforces `arbiter.yml` rules: protected paths, per-agent/per-file diff budgets, Shannon-entropy + regex credential redaction, **pre-write `PreToolUse` secret & claim interception** (`arbiter tool-hook`), and `A -> B -> A` edit-loop auto-freeze. Zero raw secrets ever hit disk on blocked writes or enter SQLite/logs. | `/api/policies`, `/api/violations`, `/api/tool-hooks/evaluate`, `PRE_COMMIT` / `PRE_PUSH` |
| **Speculative Merge Queue** | Preflights candidate branches via zero-mutation `git merge-tree --write-tree`, verifies batches in isolated ephemeral sandbox worktrees, and runs O(log N) binary bisection to blame single culprits or pairwise interaction failures. | `/api/merge-queue/preflight`, `/api/merge-queue/run` |
| **Tamper-Evident Audit & Telemetry** | Chains every control-plane receipt in SQLite using SHA-256 (`GENESIS` root), verifies chain continuity + digest integrity, computes `0–100` agent reliability scorecards, and exports Markdown/JSON incident post-mortems. | `/api/audit/verify`, `/api/metrics`, `/api/reports/incident` |
| **Live SSE Control Room UI** | Dark-mode precision web UI over `GET /api/events/stream` with live KPI strip, SSE filter chips, agent freeze/resume/complete actions, conflict/policy triage, visual bisection timeline, audit integrity banner, and keyboard shortcuts (`1`–`4`, `r`, `Esc`, `?`). | `/`, `/api/events/stream` |

---

## Fast-Path Developer CLI (`arbiter`)

Client subcommands detect and bypass Spring Boot startup cleanly via `ArbiterCli`, talking directly to the daemon (`ARBITER_URL` env var or `--url`, default `http://127.0.0.1:8080`).

- **Global flags:** `--url <url>`, `--json`, `--no-color`, `-h` / `--help`, `--version`
- **Exit codes:** `0` Success (`OK`) · `1` Command/Policy/Tamper Error (`ERROR`) · `2` Invalid CLI Usage (`USAGE`) · `3` Daemon Unreachable (`UNREACHABLE`)

<details>
<summary>Full CLI Command Reference (15 Commands)</summary>

| Command | Subcommands / Usage | Purpose |
|---|---|---|
| `status` | `arbiter status [--repo <path>]` | Daemon health, active/frozen agents, open conflicts, and open violations |
| `doctor` | `arbiter doctor [--repo <path>]` | Verifies Java 25, Git 2.38+ `merge-tree`, daemon health, audit chain, `arbiter.yml`, Git hooks, and AI tool configs |
| `init` | `arbiter init [--repo <path>] [--all] [--install-hooks] [--tools] [--claude] [--codex] [--cursor] [--gemini] [--force]` | Scaffolds `arbiter.yml`, Git hooks, and non-destructively wires Claude Code, Codex, Cursor, and MCP configs |
| `uninstall` | `arbiter uninstall [--repo <path>] [--hooks] [--tools]` | Cleanly detaches Arbiter tool hooks, MCP entries, and Git hooks while preserving user settings |
| `tool-hook` | `arbiter tool-hook <claude\|codex> [--strict]` | Fast-path stdin JSON evaluator with zero-HTTP read bypass, pre-write secret scan, and cross-session file locking |
| `agents` | `arbiter agents list\|create\|freeze\|resume\|complete\|delete` | Manages isolated agent worktrees and cooperative virtual-thread execution state |
| `conflicts` | `arbiter conflicts list [--status OPEN\|RESOLVED]`, `resolve <id> [--strategy ...]` | Inspects and resolves `LINE_HUNK`, `SAME_SYMBOL`, and `SIGNATURE_DRIFT` collisions |
| `violations` | `arbiter violations list`, `dismiss <id>`, `rollback <id>` | Reviews redacted policy/secret findings or rolls back an offending file cleanly |
| `hooks` | `arbiter hooks install\|uninstall\|status [--repo <path>] [--fail-open]` | Installs worktree-safe `pre-commit` & `pre-push` hooks with `.arbiter-backup` chaining |
| `merge` | `arbiter merge list\|enqueue\|cancel\|preflight\|run\|runs\|run-detail` | Drives `merge-tree` preflight, speculative batch runs, and bisection blame details |
| `audit` | `arbiter audit list [--agent <id>] [--action <ACTION>]`, `verify` | Queries hash-chained audit receipts or verifies SHA-256 ledger integrity |
| `metrics` | `arbiter metrics [--repo <path>]` | Displays `0–100` agent reliability scorecards and queue/policy telemetry |
| `report` | `arbiter report [--pr] [--format markdown\|json] [--limit <n>] [--out <file>]` | Exports incident post-mortems or PR verification packets (`--pr`) |
| `mcp` | `arbiter mcp config` | Prints ready-to-paste MCP client snippets for Claude Code, Cursor, and Gemini CLI |
| `demo` | `arbiter demo start [--scenario line\|semantic\|policy\|merge]`, `reset` | Runs or resets zero-API-key multi-agent demonstrations |

</details>

---

## Native MCP Server Integration

Arbiter exposes a dependency-free JSON-RPC 2.0 MCP server over Streamable HTTP at **`POST /mcp`** (with strict localhost `Origin` validation). Print ready-to-paste client configs via `GET /api/mcp/config` or `./scripts/arbiter mcp config`:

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

Scaffold `arbiter.yml` with `./scripts/arbiter init --repo <path>` (or rely on safe built-in defaults):

<details>
<summary>Default <code>arbiter.yml</code> Rules &amp; Merge Queue Policy</summary>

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

</details>

---

## Verification & Development

Run the full unit and integration suite (`143` tests across `64` test classes):

```sh
./mvnw test      # macOS / Linux
```

```cmd
mvnw.cmd test    # Windows (JDK 25)
```

Every pull request, push to `main`, and `v*` release tag runs GitHub Actions CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) across **Ubuntu, Windows, and macOS** on Temurin JDK 25 — validating launchers, running `./mvnw test`, building trimmed zero-JDK `jlink` portable archives, and executing `scripts/package-smoke-test.mjs` alongside live `Claude Code` & `Codex` tool checks.

## License

Licensed under the [MIT License](LICENSE).
