# Architecture Decisions (`DECISIONS.md`)

This document captures the core systems design decisions, tradeoffs, and runtime invariants behind **Arbiter** — a local-first Multi-Agent Workspace & Conflict Arbiter targeting Java 25 and Spring Boot 4.2.1.

---

## ADR-001: Git Worktree Isolation + Non-Destructive Git-Ref Snapshots

### Context
Running multiple coding agents concurrently against a single working directory creates immediate filesystem corruption, dirty-index races, and destructive rollbacks. Cloning the entire repository per agent wastes disk space and slows down agent startup.

### Decision
- Isolate each registered agent into a sibling worktree under `.arbiter/worktrees/<agentId>` backed by a dedicated branch `arbiter/<agentId>`, sharing the repository's `.git` object database.
- Enforce strict ID validation (`^[a-zA-Z0-9_-]{1,40}$`) and disallow `-`-prefixed refs across every `ProcessBuilder` Git invocation, draining merged output streams (`redirectErrorStream(true)`) on virtual threads with explicit timeouts and descendant process-tree termination.
- Capture recovery checkpoints as non-destructive commit trees under `refs/arbiter/snapshots/<agentId>/<snapshotId>` (preserving tracked and untracked files without mutating `HEAD` or user branches) prior to conflict resolution rollbacks (`KEEP_OWNER` / `PROMOTE_COLLIDING`) or policy file rollbacks (`ROLLBACK_FILE`).

### Tradeoffs
- **Pros:** Near-instant agent lane creation, zero full-clone disk duplication, and non-destructive time-travel restore.
- **Cons:** Git forbids checking out the exact same branch in two worktrees simultaneously, and Windows enforces case-insensitive path rules + strict file-handle locks during cleanup. Arbiter normalizes map keys case-insensitively on Windows while preserving original display casing for Git index commands (`git show HEAD:<forward-slash-path>`).

### Invariants
- Agent worktrees never live inside the target working tree's tracked source directory.
- Every `ROLLBACK_FILE` or conflict rollback creates a recoverable snapshot ref first.
- Deleting an agent removes both its worktree/branch/snapshot refs and its in-memory leases, symbol leases, and edit-loop history.

---

## ADR-002: Java 25 Virtual Threads + SQLite WAL Single-Writer Pool & Serialized Audit Appends

### Context
Arbiter coordinates concurrent worktree watchers, HTTP API requests, MCP calls, Git subprocesses, and live SSE broadcasts on a single developer workstation without requiring an external PostgreSQL/Redis server.

### Decision
- Enable Java 25 Virtual Threads (`spring.threads.virtual.enabled=true`, `Executors.newVirtualThreadPerTaskExecutor()`), allowing blocking `ProcessBuilder` Git commands and SSE subscribers to scale cleanly without thread-pool starvation.
- Store all durable state in embedded SQLite (`.arbiter/arbiter.db`) configured with `PRAGMA journal_mode=WAL;`, `PRAGMA busy_timeout=5000;`, `PRAGMA foreign_keys=ON;`, and `spring.datasource.hikari.maximum-pool-size=1`.
- Serialize `AuditLedgerRepository.append(...)` behind an explicit JVM lock + SQLite transaction rather than relying on optimistic retries.

### Tradeoffs
- **Pros:** Zero external database setup; concurrent WAL reads never block writes; serialized single-writer access eliminates `SQLITE_BUSY` write contention and guarantees `seq_id` + `prev_hash` linearity across virtual threads.
- **Cons:** Write throughput is intentionally single-node/single-process bounded, which fits a local developer control plane cleanly.

### Invariants
- `.arbiter/worktrees/` is created before Hikari initializes SQLite.
- Schema startup migrations inspect `PRAGMA table_info(...)` idempotently so existing local `.arbiter/arbiter.db` databases upgrade in place without losing rows.

---

## ADR-003: `git merge-tree --write-tree` Preflight + O(log N) Speculative Merge Bisection

### Context
Traditional pre-merge checks either block agents sequentially or leave developers guessing which branch broke compilation/tests when merging a batch of agent branches. Moreover, two branches can each pass tests alone yet break the build only when combined (pairwise interaction failure).

### Decision
- Run zero-mutation mergeability preflight using `git merge-tree --write-tree --name-only <baseRef> <candidateRef>` (Git >= 2.38, validated by `arbiter doctor`), identifying exact conflicting file paths without touching the repository working tree or index.
- Execute speculative batch verification in an ephemeral detached worktree under `.arbiter/merge-sandboxes/<sandboxId>` checked out at the base commit SHA.
- When a batch fails verification (`verifyCommand`), isolate culprits via binary-split bisection (`BisectStepRecord`): test halves recursively until individual failing branches (`FAILED_VERIFICATION`) are blamed and removed; if both halves pass independently, diagnose pairwise/multi-branch `INTERACTION_FAILURE` without corrupting `baseBranch`.

### Tradeoffs
- **Pros:** Blames the exact breaking branch in O(log N) test runs for single culprits and catches cross-branch interaction bugs before advancing `baseBranch`.
- **Cons:** Requires Git 2.38+ for `--write-tree` mode and assumes `verifyCommand` is deterministic within `verifyTimeoutSeconds`.

### Invariants
- Ephemeral `.arbiter/merge-sandboxes/` directories are always force-removed and pruned in `finally` blocks, even on failure or timeout.
- Before advancing `baseBranch` after a verified batch, Arbiter captures a rollback-safe `preMergeSnapshotRef`.

---

## ADR-004: Zero-Dependency Semantic Lexer vs External Compiler ASTs + Layered Policy & Secret Firewall

### Context
Line-overlap detection misses semantic breakage (e.g., Agent A renames or changes the arity of a Python/Java/TS method while Agent B calls the old signature from another file). At the same time, bundling heavy language-server/compiler AST JARs across Java, TypeScript, Python, and C++ would bloat a lightweight single-JAR daemon. Alongside conflict detection, agents must be blocked from leaking credentials, touching protected paths, thrashing in `A -> B -> A` edit loops, or mutating `arbiter.yml` itself.

### Decision
- Build a zero-dependency comment- and literal-aware lexer (`SourceScanner` + per-language `LanguageSymbolExtractor`s for Java, TypeScript/JavaScript, Python, and C++) powering 3 collision tiers: `LINE_HUNK`, `SAME_SYMBOL`, and cross-file `SIGNATURE_DRIFT`.
- Enforce deterministic `arbiter.yml` rules (`PROTECTED_PATH`, `DIFF_BUDGET`, `SECRET_DETECTED`, `EDIT_LOOP`) using SnakeYAML `LoaderOptions` DoS caps (`maxAliasesForCollections`, `allowRecursiveKeys(false)`, `codePointLimit`) and a Shannon-entropy + regex `SecretFirewall` across watcher scans, MCP preflight (`arbiter_check_policy`), and worktree-safe Git hooks (`git rev-parse --path-format=absolute --git-path hooks` with LF scripts and `.arbiter-backup` chaining).

### Tradeoffs
- **Pros:** Sub-millisecond parsing with zero external grammar JARs; covers 4 languages cleanly while respecting string/text-block/regex/raw-string boundaries; `arbiter.yml` and `.arbiter.yml` are protected paths by default to prevent policy self-tampering.
- **Cons:** Heuristic scanning tracks syntactic declarations, parameter arity ranges (including default/optional params), and call-site argument counts rather than full semantic type inference across third-party libraries.

### Invariants
- **Zero raw secret persistence:** Every detected secret is masked (`SecretFirewall.redactToken` / `redactText`) before entering `policy_violations`, `events`, `audit_ledger`, MCP responses, hook output, or incident reports.
- `SecretFirewall` evaluates only newly added lines (`+...`) or new untracked files so pre-existing code does not blame active agents.
- `EditLoopBreaker` records a history transition only when `contentHash` actually changes, preventing idle poll ticks from triggering false `EDIT_LOOP` freezes.

---

## ADR-005: Tamper-Evident SHA-256 Audit Ledger & Verifiable Incident Post-Mortems

### Context
When multiple autonomous agents touch a codebase, teams need cryptographic proof of what happened (creations, freezes, violations, rollbacks, hook blocks, merge culprits) that cannot be silently rewritten in SQLite after an incident.

### Decision
- Persist every control-plane receipt in `audit_ledger` chained by SHA-256 (`prev_hash` starting at `"GENESIS"` -> canonical length/pipe-delimited `entry_hash`).
- Expose `GET /api/audit/verify`, `arbiter audit verify`, MCP `arbiter_verify_audit_chain`, and the Control Room Integrity Banner to recompute every hash from seq 1 and pinpoint exact `firstBrokenSeqId` mismatches or deleted sequence gaps.
- Generate self-contained Markdown and JSON post-mortems (`IncidentReportService`) combining audit chain integrity, `0-100` agent reliability scorecards, policy summaries, and merge bisection timelines.

### Tradeoffs
- **Pros:** Immediate local tamper detection with zero PKI/KMS setup; clean single-artifact post-mortem exports for engineering reviews.
- **Cons:** Local SQLite root trust assumes an attacker cannot simultaneously forge the entire chain from `"GENESIS"` and rewrite saved external head-hash records.

### Invariants
- All free-text audit/report fields pass through `SecretFirewall.redactText(...)` as defense-in-depth.
- Chain verification checks both monotonic sequence continuity (detecting `DELETE` gaps) and SHA-256 digest equality (detecting `UPDATE` tampering).

---

## ADR-006: Single-JAR Distribution — Fast-Path CLI + Native MCP + Zero-CDN Static Control Room

### Context
Requiring developers to install Node.js, npm packages, Python virtualenvs, or separate agent SDKs defeats the goal of a one-command local control plane. Likewise, booting Spring Boot for quick CLI commands (`arbiter status`, `arbiter doctor`, `arbiter hooks status`) would add seconds of JVM startup latency to every developer invocation.

### Decision
- Detect CLI client commands (`ArbiterCli.isCliInvocation`) at the top of `ArbiterApplication.main` and route straight to `java.net.http.HttpClient` + Jackson without initializing Spring Boot, while keeping daemon (`serve` / no args / `--spring.*` / `--server.*`) inside the same executable JAR.
- Implement native JSON-RPC 2.0 MCP over Streamable HTTP (`POST /mcp` with strict localhost `Origin` validation) and stdio (`McpStdioTransport`), exposing 9 tools and 7 `arbiter://` resources without external MCP SDK dependencies.
- Serve a local, zero-CDN HTML5 + CSS3 + vanilla ES-module Control Room UI backed by `GET /api/events/stream` (`SseEmitter` with 25s virtual-thread keepalives), strictly avoiding unsafe DOM HTML injection (`innerHTML` / `outerHTML` / `insertAdjacentHTML` / `document.write`) in favor of `document.createElement` + `textContent`.

### Tradeoffs
- **Pros:** Single `mvn package` artifact runs daemon, REST API, SSE Web UI, MCP server, and fast-path CLI with zero network/CDN dependencies and deterministic offline security.
- **Cons:** UI interactions use vanilla JS modules rather than React/TypeScript build tooling, prioritizing zero-build portability and direct auditability over SPA framework abstractions.

### Invariants
- Recognized CLI subcommands exit directly via `ArbiterCli` with typed exit codes (`0` OK, `1` Error, `2` Usage, `3` Daemon Unreachable).
- Control Room static assets must maintain zero external script/stylesheet/font URLs and zero unsafe DOM HTML sinks (enforced by `ControlRoomUiIntegrationTest`).
