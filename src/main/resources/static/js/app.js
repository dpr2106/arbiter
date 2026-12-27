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

const CONTROL_ROOM_STYLES = [
  { id: 'obsidian', label: '01 · Obsidian Glass', fx: ['#3B82F6', '#10B981', '#F59E0B', '#94A3B8'] },
  { id: 'acid-glass', label: '02 · Acid Glass', fx: ['#B8FF00', '#00F5D4', '#FF2A85', '#E4FF4D'] },
  { id: 'hud', label: '03 · Mecha HUD', fx: ['#A3FF12', '#00FFD5', '#FFB800', '#EF4444'] },
  { id: 'swiss', label: '04 · Swiss Grid', fx: ['#D9FF00', '#5EFFD6', '#FF4D3D', '#E6EDF3'] },
  { id: 'chrome', label: '05 · Liquid Chrome', fx: ['#00E5FF', '#C4FF00', '#C084FC', '#E2E8F0'] },
  { id: 'crt', label: '06 · Phosphor CRT', fx: ['#00FF66', '#C8FF00', '#FFB000', '#38FF9C'] }
];

let activeStyleIndex = 0;
let fxPalette = [...CONTROL_ROOM_STYLES[0].fx];
const shockwaves = [];

function applyUiStyle(idx, animate = true) {
  activeStyleIndex = ((idx % CONTROL_ROOM_STYLES.length) + CONTROL_ROOM_STYLES.length) % CONTROL_ROOM_STYLES.length;
  const spec = CONTROL_ROOM_STYLES[activeStyleIndex];
  document.documentElement.dataset.style = spec.id;
  fxPalette = [...spec.fx];
  const btn = document.getElementById('btn-style-cycle');
  if (btn) {
    btn.textContent = `Style: ${spec.label}`;
  }
  try {
    localStorage.setItem('arbiter_ui_style', spec.id);
  } catch (_) {}
  if (animate && !window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
    document.body.classList.remove('style-switching');
    void document.body.offsetWidth;
    document.body.classList.add('style-switching');
    setTimeout(() => document.body.classList.remove('style-switching'), 350);
    if (btn) {
      const r = btn.getBoundingClientRect();
      shockwaves.push({ x: r.left + r.width / 2, y: r.top + r.height / 2, r: 8, maxR: 260, life: 1, color: fxPalette[0] });
    }
  }
}

function initBackgroundFx() {
  const canvas = document.getElementById('bg-fx-canvas');
  if (!canvas || window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
    return;
  }
  const ctx = canvas.getContext('2d');
  if (!ctx) return;

  let w = 0;
  let h = 0;
  const resize = () => {
    w = canvas.width = window.innerWidth;
    h = canvas.height = window.innerHeight;
  };
  resize();
  window.addEventListener('resize', resize);

  const particles = Array.from({ length: 24 }, (_, i) => ({
    x: Math.random() * (w || 1280),
    y: Math.random() * (h || 800),
    vx: (Math.random() - 0.5) * 0.65,
    vy: (Math.random() - 0.5) * 0.65,
    r: 2.2 + (i % 4) * 1.1,
    rot: Math.random() * Math.PI * 2,
    vrot: (Math.random() - 0.5) * 0.02,
    kind: i % 3
  }));

  let mx = -999;
  let my = -999;
  window.addEventListener('mousemove', (e) => {
    mx = e.clientX;
    my = e.clientY;
  });

  function frame() {
    if (!document.hidden) {
      ctx.clearRect(0, 0, w, h);
      const styleId = document.documentElement.dataset.style || 'obsidian';
      const tech = styleId === 'hud' || styleId === 'swiss';
      const square = styleId === 'crt';

      for (let i = 0; i < particles.length; i++) {
        const a = particles[i];
        for (let j = i + 1; j < particles.length; j++) {
          const b = particles[j];
          const d = Math.hypot(a.x - b.x, a.y - b.y);
          if (d < 150) {
            ctx.globalAlpha = (1 - d / 150) * (tech ? 0.14 : 0.07);
            ctx.strokeStyle = fxPalette[i % fxPalette.length];
            ctx.lineWidth = 1;
            ctx.beginPath();
            ctx.moveTo(a.x, a.y);
            ctx.lineTo(b.x, b.y);
            ctx.stroke();
          }
        }
        if (mx > 0 && my > 0) {
          const dm = Math.hypot(a.x - mx, a.y - my);
          if (dm < 170) {
            ctx.globalAlpha = (1 - dm / 170) * 0.18;
            ctx.strokeStyle = fxPalette[1] || fxPalette[0];
            ctx.lineWidth = 1;
            ctx.beginPath();
            ctx.moveTo(a.x, a.y);
            ctx.lineTo(mx, my);
            ctx.stroke();
          }
        }
      }

      for (let i = 0; i < particles.length; i++) {
        const p = particles[i];
        p.x += p.vx;
        p.y += p.vy;
        p.rot += p.vrot;
        if (p.x < -16) p.x = w + 16;
        if (p.x > w + 16) p.x = -16;
        if (p.y < -16) p.y = h + 16;
        if (p.y > h + 16) p.y = -16;

        ctx.save();
        ctx.translate(p.x, p.y);
        ctx.rotate(p.rot);
        ctx.fillStyle = fxPalette[i % fxPalette.length];
        ctx.strokeStyle = fxPalette[i % fxPalette.length];
        if (tech) {
          ctx.globalAlpha = 0.28;
          ctx.lineWidth = 1.2;
          if (p.kind === 0) {
            ctx.strokeRect(-p.r, -p.r, p.r * 2, p.r * 2);
          } else {
            ctx.beginPath();
            ctx.moveTo(-p.r, 0);
            ctx.lineTo(p.r, 0);
            ctx.moveTo(0, -p.r);
            ctx.lineTo(0, p.r);
            ctx.stroke();
          }
        } else if (square) {
          ctx.globalAlpha = 0.25;
          ctx.fillRect(-p.r * 0.8, -p.r * 0.8, p.r * 1.6, p.r * 1.6);
        } else {
          ctx.globalAlpha = 0.22;
          ctx.beginPath();
          ctx.arc(0, 0, p.r, 0, Math.PI * 2);
          ctx.fill();
        }
        ctx.restore();
      }

      for (let i = shockwaves.length - 1; i >= 0; i--) {
        const s = shockwaves[i];
        s.r += (s.maxR - s.r) * 0.14 + 2;
        s.life -= 0.045;
        if (s.life <= 0) {
          shockwaves.splice(i, 1);
          continue;
        }
        ctx.globalAlpha = s.life * 0.45;
        ctx.strokeStyle = s.color;
        ctx.lineWidth = 2 * s.life;
        ctx.beginPath();
        ctx.arc(s.x, s.y, s.r, 0, Math.PI * 2);
        ctx.stroke();
      }
      ctx.globalAlpha = 1;
    }
    requestAnimationFrame(frame);
  }
  requestAnimationFrame(frame);
}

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
  } else if (label && state.demoMessage) {
    label.style.color = state.demoMessageColor || 'var(--text-secondary)';
    label.textContent = state.demoMessage;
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
  toast.info('Shortcuts: [1-4] Switch Tabs | [t] Cycle UI Style | [r] Refresh | [Esc] Close Modal', 5000);
}

function wireNavigation() {
  document.querySelectorAll('.nav-tab').forEach((tab) => {
    tab.addEventListener('click', () => {
      store.setTab(tab.dataset.tab);
    });
  });

  const styleBtn = document.getElementById('btn-style-cycle');
  if (styleBtn) {
    styleBtn.addEventListener('click', () => {
      applyUiStyle(activeStyleIndex + 1, true);
    });
  }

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
      store.state.demoMessage = null;
      store.notify();
      try {
        const res = await api.demoStart(scenario);
        const msg = (res && res.summary) ? res.summary : `Scenario "${scenario}" ready.`;
        store.state.demoBusy = false;
        store.state.demoMessageColor = 'var(--accent-emerald)';
        store.state.demoMessage = msg;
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
      store.state.demoMessage = null;
      store.notify();
      try {
        await api.demoReset();
        store.state.demoBusy = false;
        store.state.demoMessageColor = 'var(--text-secondary)';
        store.state.demoMessage = 'Demo workspace reset.';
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

    if (e.key === 't' || e.key === 'T') {
      e.preventDefault();
      applyUiStyle(activeStyleIndex + 1, true);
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

let initialStyle = 0;
try {
  const urlStyle = new URLSearchParams(window.location.search).get('style');
  const savedStyle = localStorage.getItem('arbiter_ui_style');
  const found = CONTROL_ROOM_STYLES.findIndex((s) => s.id === (urlStyle || savedStyle));
  if (found >= 0) initialStyle = found;
} catch (_) {}
applyUiStyle(initialStyle, false);
initBackgroundFx();

wireNavigation();
store.subscribe(render);
store.refreshAll().catch(() => {});
store.startSse();
