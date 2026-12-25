import { api } from './api.js';
import { store } from './store.js';
import { clear, el, truncateHash } from './dom.js';
import { renderOverview } from './views/overview.js';
import { renderSafety } from './views/safety.js';
import { renderMergeQueue } from './views/mergeQueue.js';
import { renderAudit } from './views/audit.js';
import { openMcpModal, openReportModal } from './views/modals.js';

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
    b.disabled = Boolean(state.demoBusy);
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

function wireNavigation() {
  document.querySelectorAll('.nav-tab').forEach((tab) => {
    tab.addEventListener('click', () => {
      store.setTab(tab.dataset.tab);
    });
  });

  document.getElementById('btn-refresh').addEventListener('click', () => store.refreshAll());
  document.getElementById('btn-mcp-config').addEventListener('click', () => openMcpModal());
  document.getElementById('btn-export-report').addEventListener('click', () => openReportModal());

  document.querySelectorAll('[data-demo-scenario]').forEach((button) => {
    button.addEventListener('click', async () => {
      const scenario = button.dataset.demoScenario;
      const statusLabel = document.getElementById('demo-status-label');
      store.state.demoBusy = true;
      store.state.lastError = null;
      store.notify();
      try {
        const res = await api.demoStart(scenario);
        if (statusLabel) {
          statusLabel.style.color = 'var(--accent-emerald)';
          statusLabel.textContent = (res && res.summary) ? res.summary : `Scenario "${scenario}" started.`;
        }
        await store.refreshAll();
      } catch (err) {
        store.state.lastError = err.message || `Failed to run "${scenario}" scenario`;
      } finally {
        store.state.demoBusy = false;
        store.notify();
      }
    });
  });

  const resetBtn = document.getElementById('btn-demo-reset');
  if (resetBtn) {
    resetBtn.addEventListener('click', async () => {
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
      } catch (err) {
        store.state.lastError = err.message || 'Demo reset failed';
      } finally {
        store.state.demoBusy = false;
        store.notify();
      }
    });
  }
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
store.refreshAll();
store.startSse();
