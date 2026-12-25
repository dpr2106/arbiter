import { api } from '../api.js';
import { store } from '../store.js';
import { badge, btn, clear, el, formatTime, renderTable } from '../dom.js';
import { toast } from '../toast.js';

const EVENT_CATEGORIES = ['ALL', 'CONFLICT', 'POLICY', 'MERGE', 'AGENT'];

function matchesCategory(evt, category) {
  if (!category || category === 'ALL') {
    return true;
  }
  const t = String(evt.type || '').toUpperCase();
  if (category === 'CONFLICT') {
    return t.includes('CONFLICT') || t.includes('LEASE');
  }
  if (category === 'POLICY') {
    return t.includes('POLICY');
  }
  if (category === 'MERGE') {
    return t.includes('MERGE');
  }
  if (category === 'AGENT') {
    return t.includes('AGENT') || t.includes('SNAPSHOT') || t.includes('DEMO');
  }
  return true;
}

function eventTone(eventType) {
  const t = String(eventType || '').toUpperCase();
  if (t.includes('DETECTED') || t.includes('FROZEN') || t.includes('BLAMED') || t.includes('KILLED')) {
    return 'badge-danger';
  }
  if (t.includes('RESOLVED') || t.includes('CREATED') || t.includes('RESUMED')
    || t.includes('COMPLETED') || t.includes('RESTORED')) {
    return 'badge-ok';
  }
  if (t.includes('BISECT') || t.includes('STARTED') || t.includes('RESET')) {
    return 'badge-warn';
  }
  return 'badge-info';
}

function scoreToneClass(score) {
  if (score >= 80) return '';
  if (score >= 50) return 'warn';
  return 'danger';
}

async function runAgentAction(actionFn, successToast, tone = 'success') {
  try {
    store.state.lastError = null;
    await actionFn();
    await store.refreshAll();
    if (toast[tone]) {
      toast[tone](successToast);
    }
  } catch (err) {
    const msg = err.message || 'Agent action failed';
    store.state.lastError = msg;
    toast.error(msg);
    store.notify();
  }
}

function buildAgentsPanel(state) {
  const agents = state.agents || [];
  const scorecards = (state.metrics && state.metrics.agentScorecards) || [];
  const scoreByAgent = new Map(scorecards.map((s) => [s.agentId, s]));

  const rows = agents.map((agent) => {
    const sc = scoreByAgent.get(agent.agentId);
    const score = sc ? sc.reliabilityScore : null;

    const actions = el('div', { className: 'cell-actions' });
    if (agent.status === 'ACTIVE') {
      actions.appendChild(
        btn('Freeze', 'btn-sm btn-warn', () => runAgentAction(
          () => api.freezeAgent(agent.agentId),
          `Agent ${agent.agentId} frozen.`,
          'warn'
        ))
      );
      actions.appendChild(
        btn('Complete', 'btn-sm btn-success', () => runAgentAction(
          () => api.completeAgent(agent.agentId),
          `Agent ${agent.agentId} completed.`,
          'success'
        ))
      );
    } else if (agent.status === 'FROZEN') {
      actions.appendChild(
        btn('Resume', 'btn-sm btn-primary', () => runAgentAction(
          () => api.resumeAgent(agent.agentId),
          `Agent ${agent.agentId} resumed.`,
          'success'
        ))
      );
      actions.appendChild(
        btn('Complete', 'btn-sm btn-success', () => runAgentAction(
          () => api.completeAgent(agent.agentId),
          `Agent ${agent.agentId} completed.`,
          'success'
        ))
      );
    } else {
      actions.appendChild(el('span', { className: 'mono', text: '-' }));
    }

    const scoreCell = score !== null
      ? el('div', { className: 'score-wrap' },
          el('div', { className: 'score-bar-track' },
            el('div', {
              className: `score-bar-fill ${scoreToneClass(score)}`.trim(),
              style: `width: ${Math.max(0, Math.min(100, Number(score)))}%`
            })
          ),
          el('span', { className: 'mono', text: String(score) })
        )
      : el('span', { className: 'mono', text: '-' });

    return [
      el('div', {},
        el('div', { className: 'mono', text: agent.agentId }),
        el('div', { className: 'stream-meta', text: agent.branchName || '' })
      ),
      badge(agent.status),
      el('div', { className: 'mono', style: 'font-size: 11px; max-width: 240px; word-break: break-all;', text: agent.worktreePath || '-' }),
      scoreCell,
      actions
    ];
  });

  return el('section', { className: 'panel' },
    el('div', { className: 'panel-header' },
      el('span', { className: 'panel-title', text: `Agents & Worktrees (${agents.length})` }),
      el('span', { className: 'mono', style: 'font-size: 11px; color: var(--text-secondary);', text: 'Isolated Git worktree lanes' })
    ),
    el('div', { className: 'panel-body' },
      renderTable(
        ['Agent / Branch', 'Status', 'Worktree', 'Reliability', 'Actions'],
        rows,
        'No active or recorded agents yet. Launch a Live Demo scenario above or register via CLI/API.'
      )
    )
  );
}

function buildEventStreamPanel(state) {
  const category = state.eventCategory || 'ALL';
  const filtered = (state.events || []).filter((evt) => matchesCategory(evt, category));

  const chips = el('div', { className: 'chip-group' },
    EVENT_CATEGORIES.map((cat) => el('button', {
      type: 'button',
      className: `chip ${category === cat ? 'active' : ''}`.trim(),
      text: cat,
      onClick: () => store.setEventCategory(cat)
    }))
  );

  const list = filtered.length > 0
    ? el('div', { className: 'stream-list' },
        filtered.slice(0, 80).map((evt) => {
          const metaParts = [];
          if (evt.seq !== null && evt.seq !== undefined) metaParts.push(`#${evt.seq}`);
          if (evt.agentId) metaParts.push(evt.agentId);
          if (evt.filePath) metaParts.push(evt.filePath);
          if (evt.latencyMs !== null && evt.latencyMs !== undefined) metaParts.push(`${evt.latencyMs}ms`);

          return el('div', { className: 'stream-item' },
            el('span', { className: 'stream-time', text: formatTime(evt.timestamp) }),
            badge(evt.type, eventTone(evt.type)),
            el('div', {},
              el('div', { className: 'stream-msg', text: evt.message || '-' }),
              metaParts.length > 0
                ? el('div', { className: 'stream-meta', text: metaParts.join(' | ') })
                : null
            )
          );
        })
      )
    : el('div', { className: 'empty-state', text: 'No events matching the selected filter.' });

  return el('section', { className: 'panel' },
    el('div', { className: 'panel-header' },
      el('span', { className: 'panel-title', text: `Live SSE Event Stream (${filtered.length})` }),
      el('div', { className: 'panel-tools' }, chips)
    ),
    el('div', { className: 'panel-body' }, list)
  );
}

export function renderOverview(container, state) {
  if (!container) return;
  clear(container);
  container.appendChild(
    el('div', { className: 'grid-2' },
      buildAgentsPanel(state),
      buildEventStreamPanel(state)
    )
  );
}
