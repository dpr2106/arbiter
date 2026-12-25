import { api } from '../api.js';
import { store } from '../store.js';
import { badge, btn, clear, el, formatTime, renderTable } from '../dom.js';
import { toast } from '../toast.js';

async function runSafetyAction(actionFn, successMsg, tone = 'success') {
  try {
    store.state.lastError = null;
    await actionFn();
    await store.refreshAll();
    if (toast[tone]) {
      toast[tone](successMsg);
    }
  } catch (err) {
    const msg = err.message || 'Safety action failed';
    store.state.lastError = msg;
    toast.error(msg);
    store.notify();
  }
}

function conflictTierBadge(conflictType) {
  const ct = String(conflictType || 'LINE_HUNK').toUpperCase();
  if (ct === 'LINE_HUNK') {
    return badge('LINE', 'badge-warn');
  }
  return badge(`SEMANTIC: ${ct}`, 'badge-danger');
}

function buildConflictsPanel(state) {
  const conflicts = [...(state.conflicts || [])].sort((a, b) => {
    const aOpen = a.status === 'OPEN' ? 0 : 1;
    const bOpen = b.status === 'OPEN' ? 0 : 1;
    return aOpen - bOpen;
  });
  const openCount = conflicts.filter((c) => c.status === 'OPEN').length;

  const rows = conflicts.map((c) => {
    const targetLines = [];
    targetLines.push(el('div', { className: 'mono', text: c.filePath || '-' }));
    if (c.symbolName) {
      targetLines.push(el('div', { className: 'stream-meta', text: `symbol: ${c.symbolName}` }));
    }
    if (c.relatedFilePath) {
      targetLines.push(el('div', { className: 'stream-meta', text: `caller: ${c.relatedFilePath}` }));
    }
    if (c.ownerRange || c.collidingRange) {
      targetLines.push(el('div', {
        className: 'stream-meta',
        text: `lines ${c.ownerRange || '?'} vs ${c.collidingRange || '?'}`
      }));
    }

    const actions = el('div', { className: 'cell-actions' });
    if (c.status === 'OPEN') {
      actions.appendChild(
        btn('Resolve', 'btn-sm btn-primary', () => runSafetyAction(
          () => api.resolveConflict(c.conflictId, 'MARK_RESOLVED'),
          `Conflict on ${c.filePath || c.conflictId} marked resolved.`,
          'success'
        ))
      );
    } else {
      actions.appendChild(el('span', { className: 'mono', text: formatTime(c.resolvedAt) }));
    }

    return [
      el('div', { className: 'cell-actions' },
        conflictTierBadge(c.conflictType),
        badge(c.status)
      ),
      el('div', { className: 'mono' },
        el('div', { text: `${c.ownerAgentId} vs ${c.collidingAgentId}` }),
        el('div', { className: 'stream-meta', text: formatTime(c.detectedAt) })
      ),
      el('div', {}, targetLines),
      actions
    ];
  });

  return el('section', { className: 'panel' },
    el('div', { className: 'panel-header' },
      el('span', { className: 'panel-title', text: `Line & Semantic Conflicts (${openCount} open / ${conflicts.length} total)` }),
      el('span', { className: 'mono', style: 'font-size: 11px; color: var(--text-secondary);', text: 'LINE_HUNK | SAME_SYMBOL | SIGNATURE_DRIFT' })
    ),
    el('div', { className: 'panel-body' },
      renderTable(
        ['Tier / Status', 'Agents', 'File, Symbol & Ranges', 'Action'],
        rows,
        'No line or semantic conflicts recorded.'
      )
    )
  );
}

function buildViolationsPanel(state) {
  const violations = [...(state.violations || [])].sort((a, b) => {
    const aOpen = a.status === 'OPEN' ? 0 : 1;
    const bOpen = b.status === 'OPEN' ? 0 : 1;
    return aOpen - bOpen;
  });
  const openCount = violations.filter((v) => v.status === 'OPEN').length;

  const rows = violations.map((v) => {
    const actions = el('div', { className: 'cell-actions' });
    if (v.status === 'OPEN') {
      actions.appendChild(
        btn('Dismiss', 'btn-sm', () => runSafetyAction(
          () => api.resolveViolation(v.violationId, 'DISMISS'),
          `Violation (${v.ruleType}) dismissed.`,
          'info'
        ))
      );
      if (v.filePath) {
        actions.appendChild(
          btn('Rollback File', 'btn-sm btn-danger', () => runSafetyAction(
            () => api.resolveViolation(v.violationId, 'ROLLBACK_FILE'),
            `Rolled back ${v.filePath} via snapshot.`,
            'warn'
          ))
        );
      }
    } else {
      actions.appendChild(el('span', { className: 'mono', text: formatTime(v.resolvedAt) }));
    }

    const evidence = el('div', {},
      el('div', { style: 'font-size: 12px;', text: v.detail || '-' }),
      v.redactedSnippet
        ? el('div', { className: 'stream-meta', text: v.redactedSnippet })
        : null
    );

    return [
      el('div', { className: 'cell-actions' },
        badge(v.ruleType, v.ruleType === 'SECRET_DETECTED' ? 'badge-danger' : 'badge-warn'),
        badge(v.action)
      ),
      badge(v.status),
      el('div', { className: 'mono' },
        el('div', { text: v.agentId }),
        el('div', { className: 'stream-meta', text: v.filePath || '(repo-wide)' })
      ),
      evidence,
      actions
    ];
  });

  return el('section', { className: 'panel' },
    el('div', { className: 'panel-header' },
      el('span', { className: 'panel-title', text: `Policy & Secret Firewall (${openCount} open / ${violations.length} total)` }),
      el('span', { className: 'mono', style: 'font-size: 11px; color: var(--text-secondary);', text: 'Redacted evidence only' })
    ),
    el('div', { className: 'panel-body' },
      renderTable(
        ['Rule / Action', 'Status', 'Agent / File', 'Redacted Evidence', 'Actions'],
        rows,
        'No policy violations or secret detections recorded.'
      )
    )
  );
}

export function renderSafety(container, state) {
  if (!container) return;
  clear(container);
  container.appendChild(
    el('div', { style: 'display: flex; flex-direction: column; gap: 14px;' },
      buildConflictsPanel(state),
      buildViolationsPanel(state)
    )
  );
}
