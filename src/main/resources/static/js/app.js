import { api } from './api.js';
import { store } from './store.js';
import { clear, el, truncateHash } from './dom.js';
import { toast } from './toast.js';
import { renderOverview } from './views/overview.js';
import { renderSafety } from './views/safety.js';
import { renderMergeQueue } from './views/mergeQueue.js';
import { renderAudit } from './views/audit.js';
import { closeModal, isModalOpen, openMcpModal, openReportModal } from './views/modals.js';

const TAB_KEYS = {
  '1': 'overview',
  '2': 'safety',
  '3': 'merge',
  '4': 'audit'
};

function isEditableElement(target) {
  if (!target || !(target instanceof Element)) {
    return false;
  }
  const tag = target.tagName;
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || target.isContentEditable;
}

function updateTopBar(state) {
  const healthPill = document.getElementById('pill-health');
  const healthText = document.getElementById('pill-health-text');
  if (state.health) {
    const up = state.health.status === 'UP';
    healthPill.className = `pill ${up ? 'pill-ok' : 'pill-danger'}`;
    healthText.textContent = `${state.health.status} | Java ${state.health.javaVersion}`
      + (state.health.virtualThread ? ' | VT' : '');
  } else {
    healthPill.className = 'pill pill-danger';
    healthText.textContent = 'Daemon: Offline';
  }

  const ssePill = document.getElementById('pill-sse');
  const sseText = document.getElementById('pill-sse-text');
  ssePill.className = state.sseStatus === 'LIVE' ? 'pill pill-ok' : 'pill pill-warn';
  sseText.textContent = `SSE: ${state.sseStatus}`;

  const auditPill = document.getElementById('pill-audit');
  const auditText = document.getElementById('pill-audit-text');
  if (state.auditVerify) {
    const valid = Boolean(state.auditVerify.valid);
    auditPill.className = `pill ${valid ? 'pill-ok' : 'pill-danger'}`;
    auditText.textContent = valid
      ? `SHA-256 VALID (${state.auditVerify.verifiedEntries})`
      : `TAMPERED @ seq ${state.auditVerify.firstBrokenSeqId}`;
  }

  const refreshBtn = document.getElementById('btn-refresh');
  if (refreshBtn) {
    const busy = Boolean(state.refreshing);
    refreshBtn.disabled = busy;
    refreshBtn.textContent = busy ? 'Refreshing...' : 'Refresh';
  }
}

function renderShellKpis(state) {
  const strip = document.getElementById('kpi-strip');
  clear(strip);
  const m = state.metrics || {};
  const pm = m.policyMetrics || {};
  const mq = m.mergeQueueMetrics || {};
  const audit = state.auditVerify || {};

  const cards = [
    ['Agents', `${m.activeAgents ?? 0} / ${m.frozenAgents ?? 0}`, `${m.completedAgents ?? 0} completed`],
    ['Open Conflicts', `${(m.openLineConflicts ?? 0) + (m.openSemanticConflicts ?? 0)}`,
      `${m.openLineConflicts ?? 0} line | ${m.openSemanticConflicts ?? 0} semantic`],
    ['Policy Firewall', `${pm.secretsBlocked ?? 0}`, `${pm.openViolations ?? 0} open | ${pm.totalViolations ?? 0} total`],
    ['Merge Queue', `${mq.totalMergedBranches ?? 0} / ${mq.totalBlamedBranches ?? 0}`,
      `${mq.totalBisectSteps ?? 0} bisect steps`],
    ['Audit Chain', `${audit.verifiedEntries ?? 0}`, `head ${truncateHash(audit.headHash, 12)}`]
  ];

  for (const [label, value, sub] of cards) {
    strip.appendChild(el('div', { className: 'kpi-card' },
      el('div', { className: 'kpi-label', text: label }),
      el('div', { className: 'kpi-value', text: value }),
      el('div', { className: 'kpi-sub', text: sub })
    ));
  }
}

function updateDemoBar(state) {
  const demoButtons = document.querySelectorAll('[data-demo-scenario]');
  demoButtons.forEach((b) => {
    const busy = Boolean(state.demoBusy);
    b.disabled = busy;
    if (!b.dataset.baseLabel) {
      b.dataset.baseLabel = b.textContent;
    }
    b.textContent = (busy && b.dataset.activeScenario === 'true')
      ? 'Running...'
      : b.dataset.baseLabel;
  });
  const resetBtn = document.getElementById('btn-demo-reset');
  if (resetBtn) {
    resetBtn.disabled = Boolean(state.demoBusy);
  }

  const label = document.getElementById('demo-status-label');
  if (label && state.lastError) {
    label.style.color = 'var(--accent-crimson)';
    label.textContent = `Error: ${state.lastError}`;
  } else if (label && state.demoBusy) {
    label.style.color = 'var(--accent-amber)';
    label.textContent = 'Running scenario...';
  }
}

async function manualRefresh() {
  if (store.state.refreshing) return;
  try {
    await store.refreshAll();
    toast.info('Control Room state refreshed.', 2500);
  } catch (err) {
    toast.error(err.message || 'Refresh failed');
  }
}

function showShortcutHelp() {
  toast.info('Shortcuts: [1-4] Switch Tabs | [r] Refresh | [Esc] Close Modal', 5000);
}

function wireNavigation() {
  document.querySelectorAll('.nav-tab').forEach((tab) => {
    tab.addEventListener('click', () => {
      store.setTab(tab.dataset.tab);
    });
  });

  document.getElementById('btn-refresh').addEventListener('click', manualRefresh);
  document.getElementById('btn-mcp-config').addEventListener('click', () => openMcpModal());
  document.getElementById('btn-export-report').addEventListener('click', () => openReportModal());

  const shortcutHintBtn = document.getElementById('btn-shortcuts-hint');
  if (shortcutHintBtn) {
    shortcutHintBtn.addEventListener('click', showShortcutHelp);
  }

  document.querySelectorAll('[data-demo-scenario]').forEach((button) => {
    button.addEventListener('click', async () => {
      if (store.state.demoBusy) return;
      const scenario = button.dataset.demoScenario;
      const statusLabel = document.getElementById('demo-status-label');
      button.dataset.activeScenario = 'true';
      store.state.demoBusy = true;
      store.state.lastError = null;
      store.notify();
      try {
        const res = await api.demoStart(scenario);
        const msg = (res && res.summary) ? res.summary : `Scenario "${scenario}" started.`;
        if (statusLabel) {
          statusLabel.style.color = 'var(--accent-emerald)';
          statusLabel.textContent = msg;
        }
        await store.refreshAll();
        toast.success(`Demo "${scenario}" ready.`);
      } catch (err) {
        const msg = err.message || `Failed to run "${scenario}" scenario`;
        store.state.lastError = msg;
        toast.error(msg);
      } finally {
        delete button.dataset.activeScenario;
        store.state.demoBusy = false;
        store.notify();
      }
    });
  });

  const resetBtn = document.getElementById('btn-demo-reset');
  if (resetBtn) {
    resetBtn.addEventListener('click', async () => {
      if (store.state.demoBusy) return;
      const statusLabel = document.getElementById('demo-status-label');
      store.state.demoBusy = true;
      store.state.lastError = null;
      store.notify();
      try {
        await api.demoReset();
        if (statusLabel) {
          statusLabel.style.color = 'var(--text-secondary)';
          statusLabel.textContent = 'Demo workspace reset.';
        }
        await store.refreshAll();
        toast.info('Demo workspace reset.');
      } catch (err) {
        const msg = err.message || 'Demo reset failed';
        store.state.lastError = msg;
        toast.error(msg);
      } finally {
        store.state.demoBusy = false;
        store.notify();
      }
    });
  }

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      if (isModalOpen()) {
        e.preventDefault();
        closeModal();
      }
      return;
    }

    if (e.ctrlKey || e.metaKey || e.altKey || isEditableElement(e.target) || isModalOpen()) {
      return;
    }

    if (TAB_KEYS[e.key]) {
      e.preventDefault();
      store.setTab(TAB_KEYS[e.key]);
      return;
    }

    if (e.key === 'r' || e.key === 'R') {
      e.preventDefault();
      manualRefresh();
      return;
    }

    if (e.key === '?') {
      e.preventDefault();
      showShortcutHelp();
    }
  });
}

function render(state) {
  updateTopBar(state);
  updateDemoBar(state);
  renderShellKpis(state);

  document.querySelectorAll('.nav-tab').forEach((tab) => {
    tab.classList.toggle('active', tab.dataset.tab === state.activeTab);
  });

  for (const name of ['overview', 'safety', 'merge', 'audit']) {
    const section = document.getElementById(`view-${name}`);
    if (section) {
      section.classList.toggle('hidden', state.activeTab !== name);
    }
  }

  if (state.activeTab === 'overview') {
    renderOverview(document.getElementById('view-overview'), state);
  } else if (state.activeTab === 'safety') {
    renderSafety(document.getElementById('view-safety'), state);
  } else if (state.activeTab === 'merge') {
    renderMergeQueue(document.getElementById('view-merge'), state);
  } else if (state.activeTab === 'audit') {
    renderAudit(document.getElementById('view-audit'), state);
  }
}

wireNavigation();
store.subscribe(render);
store.refreshAll().catch(() => {});
store.startSse();
