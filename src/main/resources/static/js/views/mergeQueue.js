import { api } from '../api.js';
import { store } from '../store.js';
import { badge, btn, clear, el, formatTime, renderTable } from '../dom.js';
import { toast } from '../toast.js';

let draftRepoPath = null;
let draftBaseBranch = null;
let runningQueue = false;

function resolveDefaultRepo(state) {
  const entries = state.queueEntries || [];
  const activeEntry = entries.find((e) => e.status === 'QUEUED') || entries[0];
  if (activeEntry && activeEntry.repoPath) {
    return { repoPath: activeEntry.repoPath, baseBranch: activeEntry.baseBranch || 'main' };
  }
  const agents = state.agents || [];
  const activeAgent = agents.find((a) => a.status === 'ACTIVE' || a.status === 'FROZEN') || agents[0];
  if (activeAgent && activeAgent.repoPath) {
    return { repoPath: activeAgent.repoPath, baseBranch: 'main' };
  }
  return { repoPath: '', baseBranch: 'main' };
}

async function handleRunQueue(repoPath, baseBranch) {
  if (runningQueue) return;
  if (!repoPath || !repoPath.trim()) {
    const msg = 'Repository path is required to run the merge queue.';
    store.state.lastError = msg;
    toast.warn(msg);
    store.notify();
    return;
  }
  runningQueue = true;
  store.state.lastError = null;
  store.notify();
  try {
    const run = await api.runMergeQueue(repoPath.trim(), (baseBranch || 'main').trim());
    await store.refreshAll();
    const blamedCount = (run && run.blamedAgentIds) ? run.blamedAgentIds.length : 0;
    const mergedCount = (run && run.mergedAgentIds) ? run.mergedAgentIds.length : 0;
    if (blamedCount > 0) {
      toast.warn(`Merge run finished: ${mergedCount} merged, ${blamedCount} blamed culprit(s).`);
    } else {
      toast.success((run && run.summary) || `Merge queue run completed (${mergedCount} merged).`);
    }
  } catch (err) {
    const msg = err.message || 'Merge queue run failed';
    store.state.lastError = msg;
    toast.error(msg);
  } finally {
    runningQueue = false;
    store.notify();
  }
}

async function handleCancelEntry(entryId) {
  try {
    store.state.lastError = null;
    await api.cancelMergeEntry(entryId);
    await store.refreshAll();
    toast.info(`Cancelled merge queue entry ${entryId}.`);
  } catch (err) {
    const msg = err.message || 'Failed to cancel queued entry';
    store.state.lastError = msg;
    toast.error(msg);
    store.notify();
  }
}

function buildQueueEntriesPanel(state) {
  const entries = state.queueEntries || [];
  const defaults = resolveDefaultRepo(state);
  if (draftRepoPath === null || (!draftRepoPath && defaults.repoPath)) {
    draftRepoPath = defaults.repoPath;
  }
  if (draftBaseBranch === null) {
    draftBaseBranch = defaults.baseBranch;
  }

  const repoInput = el('input', {
    type: 'text',
    className: 'input',
    placeholder: 'Repository path...',
    value: draftRepoPath || '',
    style: 'min-width: 240px;',
    onInput: (e) => { draftRepoPath = e.target.value; }
  });

  const baseInput = el('input', {
    type: 'text',
    className: 'input',
    placeholder: 'main',
    value: draftBaseBranch || 'main',
    style: 'width: 96px;',
    onInput: (e) => { draftBaseBranch = e.target.value; }
  });

  const runButton = btn(
    runningQueue ? 'Verifying...' : 'Run Queue',
    'btn-sm btn-primary',
    () => handleRunQueue(draftRepoPath, draftBaseBranch),
    runningQueue
  );

  const rows = entries.map((entry) => {
    const blameDetails = [];
    if (entry.blameReason) {
      blameDetails.push(el('div', { style: 'font-size: 12px;', text: entry.blameReason }));
    }
    if (entry.interactingAgentId) {
      blameDetails.push(el('div', {
        className: 'stream-meta',
        text: `Interacting agent: ${entry.interactingAgentId}`
      }));
    }
    if (entry.errorTail) {
      blameDetails.push(
        el('details', { style: 'margin-top: 4px;' },
          el('summary', { className: 'mono', style: 'font-size: 11px; cursor: pointer; color: var(--accent-crimson);', text: 'View build error tail' }),
          el('pre', { className: 'error-tail-box', text: entry.errorTail })
        )
      );
    }

    const actions = entry.status === 'QUEUED'
      ? btn('Cancel', 'btn-sm btn-danger', () => handleCancelEntry(entry.entryId))
      : el('span', { className: 'mono', text: formatTime(entry.updatedAt) });

    return [
      el('span', { className: 'mono', text: `#${entry.position}` }),
      el('div', { className: 'mono' },
        el('div', { text: `${entry.agentId} (${entry.branchName})` }),
        el('div', { className: 'stream-meta', text: `base: ${entry.baseBranch}` })
      ),
      badge(entry.status),
      blameDetails.length > 0 ? el('div', {}, blameDetails) : el('span', { className: 'mono', text: '-' }),
      actions
    ];
  });

  return el('section', { className: 'panel' },
    el('div', { className: 'panel-header' },
      el('span', { className: 'panel-title', text: `Speculative Merge Queue (${entries.length})` }),
      el('div', { className: 'panel-tools' }, repoInput, baseInput, runButton)
    ),
    el('div', { className: 'panel-body' },
      renderTable(
        ['Pos', 'Agent / Branch', 'Status', 'Blame / Build Output', 'Action'],
        rows,
        'Merge queue is empty. Launch the Merge Bisection demo or enqueue branches via CLI/MCP.'
      )
    )
  );
}

function stepTone(outcome) {
  const o = String(outcome || '').toUpperCase();
  if (o === 'PASS') return 'badge-ok';
  if (o === 'CONFLICT' || o === 'BUILD_FAILED') return 'badge-danger';
  return 'badge-warn';
}

function findBlamedEntriesForRun(run, entries) {
  const blamedIds = new Set(run.blamedAgentIds || []);
  return (entries || []).filter((e) => blamedIds.has(e.agentId) && e.errorTail);
}

function buildMergeRunsPanel(state) {
  const runs = state.mergeRuns || [];
  const entries = state.queueEntries || [];

  const content = runs.length > 0
    ? el('div', { className: 'run-list' },
        runs.map((run) => {
          const merged = run.mergedAgentIds || [];
          const blamed = run.blamedAgentIds || [];
          const steps = run.bisectSteps || [];
          const blamedWithTails = findBlamedEntriesForRun(run, entries);

          const headerRight = el('div', { className: 'cell-actions' },
            badge(`merged: ${merged.length}`, 'badge-ok'),
            badge(`blamed: ${blamed.length}`, blamed.length > 0 ? 'badge-danger' : 'badge-info')
          );

          const timeline = steps.length > 0
            ? el('div', { className: 'bisect-timeline' },
                steps.map((step) => el('div', { className: 'bisect-step' },
                  el('span', { className: 'mono', text: `Step #${step.stepIndex}` }),
                  badge(step.outcome, stepTone(step.outcome)),
                  el('span', { className: 'mono', text: (step.candidateAgentIds || []).join(', ') || '-' }),
                  el('span', { style: 'font-size: 12px; color: var(--text-secondary);', text: step.detail || '-' }),
                  el('span', { className: 'mono', style: 'text-align: right;', text: `${step.durationMs ?? 0}ms` })
                ))
              )
            : el('div', { className: 'empty-state', text: 'No bisection steps recorded for this run.' });

          const errorDetails = blamedWithTails.map((entry) =>
            el('details', {},
              el('summary', {
                className: 'mono',
                style: 'font-size: 11px; cursor: pointer; color: var(--accent-crimson);',
                text: `Blamed Culprit ${entry.agentId} (${entry.status}) — Expand verification error tail`
              }),
              el('pre', { className: 'error-tail-box', text: entry.errorTail })
            )
          );

          return el('article', { className: 'run-card' },
            el('div', { className: 'run-card-header' },
              el('div', {},
                el('div', { className: 'mono', style: 'font-weight: 600;', text: `${run.runId} -> ${run.baseBranch}` }),
                el('div', {
                  className: 'stream-meta',
                  text: `${formatTime(run.startedAt)} | cmd: ${run.verifyCommand || '-'} | snapshot: ${run.preMergeSnapshotRef || '-'}`
                })
              ),
              headerRight
            ),
            el('div', { style: 'font-size: 12px;', text: run.summary || '-' }),
            merged.length > 0
              ? el('div', { className: 'stream-meta', text: `Merged branches: ${merged.join(', ')}` })
              : null,
            blamed.length > 0
              ? el('div', { className: 'stream-meta', style: 'color: #FCA5A5;', text: `Blamed culprits: ${blamed.join(', ')}` })
              : null,
            timeline,
            errorDetails
          );
        })
      )
    : el('div', { className: 'empty-state', text: 'No speculative merge verification runs recorded yet.' });

  return el('section', { className: 'panel' },
    el('div', { className: 'panel-header' },
      el('span', { className: 'panel-title', text: `Speculative Merge Runs & Bisection Timeline (${runs.length})` }),
      el('span', { className: 'mono', style: 'font-size: 11px; color: var(--text-secondary);', text: 'Binary-split build-blame isolation' })
    ),
    el('div', { className: 'panel-body' }, content)
  );
}

export function renderMergeQueue(container, state) {
  if (!container) return;
  clear(container);
  container.appendChild(
    el('div', { style: 'display: flex; flex-direction: column; gap: 14px;' },
      buildQueueEntriesPanel(state),
      buildMergeRunsPanel(state)
    )
  );
}
