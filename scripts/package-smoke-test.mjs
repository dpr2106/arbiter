import { execFileSync, spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import assert from 'node:assert/strict';

const bundleRoot = path.resolve(process.argv[2] || '.');
const isWin = process.platform === 'win32';
const launcher = path.join(bundleRoot, 'scripts', isWin ? 'arbiter.cmd' : 'arbiter');

function runArbiter(args, options = {}) {
  const execCmd = isWin ? 'cmd.exe' : launcher;
  const execArgs = isWin ? ['/c', launcher, ...args] : args;
  const res = spawnSync(execCmd, execArgs, {
    encoding: 'utf8',
    ...options,
  });
  if (res.error) throw res.error;
  return res;
}

function getFreePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on('error', reject);
    srv.listen(0, '127.0.0.1', () => {
      const { port } = srv.address();
      srv.close(() => resolve(port));
    });
  });
}

async function waitForHealth(port) {
  for (let i = 0; i < 40; i++) {
    try {
      const res = await fetch(`http://127.0.0.1:${port}/api/health`);
      if (res.ok) {
        return await res.json();
      }
    } catch {}
    await new Promise((r) => setTimeout(r, 400));
  }
  throw new Error(`Bundled Arbiter daemon did not become healthy on port ${port}`);
}

const cleanEnv = { ...process.env };
delete cleanEnv.JAVA_HOME;

const ver = runArbiter(['--version'], { env: cleanEnv });
assert.equal(ver.status, 0, `version failed: ${ver.stderr}`);
assert.match(ver.stdout, /arbiter-cli\s+1\.\d+\.\d+/);

const tmpRepo = fs.mkdtempSync(path.join(os.tmpdir(), 'arbiter-smoke-'));
let daemonProc = null;
try {
  execFileSync('git', ['init'], { cwd: tmpRepo, stdio: 'pipe' });

  const initRes = runArbiter(['init', '--repo', tmpRepo, '--tools', '--json'], { env: cleanEnv });
  assert.equal(initRes.status, 0, `init failed: ${initRes.stderr}`);
  const initJson = JSON.parse(initRes.stdout);
  assert.equal(initJson.initialized, true);
  assert.ok(fs.existsSync(path.join(tmpRepo, 'arbiter.yml')));
  assert.ok(fs.existsSync(path.join(tmpRepo, '.claude', 'settings.local.json')));
  assert.ok(fs.existsSync(path.join(tmpRepo, '.codex', 'hooks.json')));
  assert.ok(fs.existsSync(path.join(tmpRepo, '.mcp.json')));

  const port = await getFreePort();
  const dbPath = path.join(tmpRepo, '.arbiter', 'smoke.db');
  const wtDir = path.join(tmpRepo, '.arbiter', 'smoke-wt');
  const daemonArgs = [
    `--server.port=${port}`,
    `--spring.datasource.url=jdbc:sqlite:${dbPath}`,
    `--arbiter.worktrees-dir=${wtDir}`,
    '--arbiter.watcher.enabled=false',
  ];
  const execCmd = isWin ? 'cmd.exe' : launcher;
  const execArgs = isWin ? ['/c', launcher, ...daemonArgs] : daemonArgs;
  daemonProc = spawn(execCmd, execArgs, { env: cleanEnv, stdio: 'ignore' });

  const health = await waitForHealth(port);
  assert.equal(health.status, 'UP');

  const hookEnv = { ...cleanEnv, ARBITER_URL: `http://127.0.0.1:${port}` };
  const secretPayload = JSON.stringify({
    hook_event_name: 'PreToolUse',
    session_id: 'smoke-claude',
    cwd: tmpRepo,
    tool_name: 'Write',
    tool_input: {
      file_path: 'src/Secret.java',
      content: `class Secret { String key = "AKIA${'9876543210ZYXWVU'}"; }`,
    },
  });
  const hookRes = runArbiter(['--url', `http://127.0.0.1:${port}`, 'tool-hook', 'claude', '--strict'], { env: cleanEnv, input: secretPayload });
  assert.equal(hookRes.status, 0, `tool-hook failed (${hookRes.status}): stdout=${hookRes.stdout} stderr=${hookRes.stderr}`);
  assert.ok(hookRes.stdout.trim().length > 0, `tool-hook empty stdout (stderr=${hookRes.stderr})`);
  const hookJson = JSON.parse(hookRes.stdout);
  assert.equal(hookJson.hookSpecificOutput?.permissionDecision, 'deny');

  const uninstallRes = runArbiter(['uninstall', '--repo', tmpRepo, '--tools', '--json'], { env: cleanEnv });
  assert.equal(uninstallRes.status, 0, `uninstall failed: ${uninstallRes.stderr}`);
  assert.equal(fs.existsSync(path.join(tmpRepo, '.codex', 'hooks.json')), false);
  assert.equal(fs.existsSync(path.join(tmpRepo, '.mcp.json')), false);

  const claudeTools = process.env.CLAUDE_BIN;
  const codexTools = process.env.CODEX_BIN;
  if (claudeTools && fs.existsSync(claudeTools)) {
    const claudeVer = spawnSync(claudeTools, ['--version'], { encoding: 'utf8', shell: isWin });
    assert.equal(claudeVer.status, 0, `claude CLI check failed: ${claudeVer.stderr}`);
  }
  if (codexTools && fs.existsSync(codexTools)) {
    const codexVer = spawnSync(process.execPath, [codexTools, '--version'], { encoding: 'utf8' });
    assert.equal(codexVer.status, 0, `codex CLI check failed: ${codexVer.stderr}`);
  }

  console.log('Arbiter zero-JDK portable bundle + daemon + live tool-hook smoke verification PASSED');
} finally {
  if (daemonProc && !daemonProc.killed) {
    try {
      if (isWin && daemonProc.pid) {
        execFileSync('taskkill', ['/PID', String(daemonProc.pid), '/T', '/F'], { stdio: 'ignore' });
      } else {
        daemonProc.kill('SIGKILL');
      }
    } catch {}
  }
  fs.rmSync(tmpRepo, { recursive: true, force: true });
}
