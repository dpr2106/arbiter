import { store } from './store.js';
import { clear, el, truncateHash } from './dom.js';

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

function wireNavigation() {
  document.querySelectorAll('.nav-tab').forEach((tab) => {
    tab.addEventListener('click', () => {
      store.setTab(tab.dataset.tab);
    });
  });

  document.getElementById('btn-refresh').addEventListener('click', () => store.refreshAll());
}

function render(state) {
  updateTopBar(state);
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
}

wireNavigation();
store.subscribe(render);
store.refreshAll();
store.startSse();
