import { store } from '../store.js';
import { badge, btn, clear, el, formatTime, renderTable, truncateHash } from '../dom.js';
import { toast } from '../toast.js';

const AUDIT_ACTIONS = [
  '',
  'AGENT_CREATED',
  'AGENT_FROZEN',
  'AGENT_RESUMED',
  'AGENT_COMPLETED',
  'POLICY_VIOLATION',
  'POLICY_DISMISSED',
  'FILE_ROLLED_BACK',
  'SNAPSHOT_RESTORED',
  'HOOK_ALLOWED',
  'HOOK_BLOCKED',
  'MERGE_ENQUEUED',
  'MERGE_CULPRIT_BLAMED',
  'MERGE_RUN_COMPLETED'
];

function scoreToneClass(score) {
  if (score >= 80) return '';
  if (score >= 50) return 'warn';
  return 'danger';
}

async function verifyAuditNow() {
  try {
    const verify = await store.refreshAuditOnly();
    if (verify && verify.valid) {
      toast.success(`Audit chain verified (${verify.verifiedEntries} entries valid).`);
    } else if (verify) {
      toast.error(`Tamper detected at seq #${verify.firstBrokenSeqId}: ${verify.failureReason || 'hash mismatch'}`);
    }
  } catch (err) {
    toast.error(err.message || 'Audit verification failed');
  }
}

function buildIntegrityBanner(state) {
  const verify = state.auditVerify;
  const busy = Boolean(state.auditVerifying);
  const label = busy ? 'Verifying...' : 'Verify Integrity';

  if (!verify) {
    return el('div', { className: 'banner' },
      el('span', { className: 'mono', text: 'Audit chain verification pending...' }),
      btn(label, 'btn-sm', verifyAuditNow, busy)
    );
  }

  const valid = Boolean(verify.valid);
  const statusText = valid
    ? `SHA-256 HASH CHAIN VALID — ${verify.verifiedEntries} / ${verify.totalEntries} entries verified`
    : `TAMPER DETECTED AT SEQ #${verify.firstBrokenSeqId} — ${verify.failureReason || 'hash mismatch'}`;

  return el('div', { className: `banner ${valid ? 'banner-ok' : 'banner-danger'}` },
    el('div', {},
      el('div', { className: 'mono', style: 'font-weight: 600;', text: statusText }),
      el('div', { className: 'stream-meta', text: `headHash: ${verify.headHash || 'GENESIS'}` })
    ),
    btn(label, valid ? 'btn-sm btn-success' : 'btn-sm btn-danger', verifyAuditNow, busy)
  );
}

function buildScorecardsPanel(state) {
  const scorecards = (state.metrics && state.metrics.agentScorecards) || [];
  const rows = scorecards.map((sc) => {
    const score = Number(sc.reliabilityScore ?? 0);
    return [
      el('span', { className: 'mono', text: sc.agentId }),
      badge(sc.status),
      el('span', { className: 'mono', text: String(sc.conflictsCount ?? 0) }),
      el('span', { className: 'mono', text: `${sc.openViolationsCount ?? 0} open / ${sc.totalViolationsCount ?? 0}` }),
      el('span', { className: 'mono', text: `${sc.mergesSucceeded ?? 0} ok | ${sc.mergesBlamed ?? 0} blamed | ${sc.interactionFailures ?? 0} int` }),
      el('div', { className: 'score-wrap' },
        el('div', { className: 'score-bar-track' },
          el('div', {
            className: `score-bar-fill ${scoreToneClass(score)}`.trim(),
            style: `width: ${Math.max(0, Math.min(100, score))}%`
          })
        ),
        el('span', { className: 'mono', text: `${score}/100` })
      )
    ];
  });

  return el('section', { className: 'panel' },
    el('div', { className: 'panel-header' },
      el('span', { className: 'panel-title', text: `Agent Reliability Scorecards (${scorecards.length})` }),
      el('span', { className: 'mono', style: 'font-size: 11px; color: var(--text-secondary);', text: '0-100 deterministic reliability index' })
    ),
    el('div', { className: 'panel-body' },
      renderTable(
        ['Agent', 'Status', 'Conflicts', 'Violations', 'Merges (OK/Blame/Int)', 'Score'],
        rows,
        'No agent scorecards available yet.'
      )
    )
  );
}

function buildAuditLedgerPanel(state) {
  const entries = state.auditEntries || [];
  const filters = state.auditFilters || { agentId: '', action: '' };

  let pendingAgent = filters.agentId || '';
  let pendingAction = filters.action || '';

  const agentInput = el('input', {
    type: 'text',
    className: 'input',
    placeholder: 'Filter agentId...',
    value: pendingAgent,
    style: 'width: 140px;',
    onInput: (e) => { pendingAgent = e.target.value; }
  });

  const actionSelect = el('select', {
    className: 'select',
    onChange: (e) => {
      pendingAction = e.target.value;
      store.setAuditFilters({ agentId: pendingAgent.trim(), action: pendingAction });
    }
  },
  AUDIT_ACTIONS.map((act) => el('option', {
    value: act,
    selected: act === pendingAction,
    text: act || 'All Actions'
  }))
  );

  const applyBtn = btn('Filter', 'btn-sm', () => {
    store.setAuditFilters({ agentId: pendingAgent.trim(), action: pendingAction });
  });

  const clearBtn = btn('Reset', 'btn-sm', () => {
    pendingAgent = '';
    pendingAction = '';
    store.setAuditFilters({ agentId: '', action: '' });
  });

  const rows = entries.map((entry) => [
    el('span', { className: 'mono', text: `#${entry.seqId}` }),
    el('span', { className: 'mono', text: formatTime(entry.timestamp) }),
    el('div', { className: 'cell-actions' },
      badge(entry.action),
      badge(entry.outcome)
    ),
    el('div', { className: 'mono' },
      el('div', { text: entry.agentId || '-' }),
      el('div', { className: 'stream-meta', text: `actor: ${entry.actor || '-'}` })
    ),
    el('span', { className: 'mono', style: 'font-size: 11px;', text: entry.resourceRef || '-' }),
    el('div', {
      className: 'mono',
      style: 'font-size: 11px;',
      title: `prevHash: ${entry.prevHash}\nentryHash: ${entry.entryHash}`,
      text: `${truncateHash(entry.prevHash, 8)} -> ${truncateHash(entry.entryHash, 12)}`
    })
  ]);

  return el('section', { className: 'panel' },
    el('div', { className: 'panel-header' },
      el('span', { className: 'panel-title', text: `SHA-256 Hash-Chained Audit Ledger (${entries.length})` }),
      el('div', { className: 'panel-tools' }, agentInput, actionSelect, applyBtn, clearBtn)
    ),
    el('div', { className: 'panel-body' },
      renderTable(
        ['Seq', 'Time', 'Action / Outcome', 'Agent / Actor', 'Resource', 'Hash Chain'],
        rows,
        'No audit receipts matching current filters.'
      )
    )
  );
}

export function renderAudit(container, state) {
  if (!container) return;
  clear(container);
  container.appendChild(
    el('div', { style: 'display: flex; flex-direction: column; gap: 14px;' },
      buildIntegrityBanner(state),
      buildScorecardsPanel(state),
      buildAuditLedgerPanel(state)
    )
  );
}
