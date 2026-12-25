import { btn, el } from './dom.js';

const MAX_TOASTS = 5;
const LABELS = {
  success: 'OK',
  info: 'INFO',
  warn: 'WARN',
  error: 'ERROR'
};

function getRoot() {
  let root = document.getElementById('toast-root');
  if (!root) {
    root = el('div', { id: 'toast-root', className: 'toast-stack', 'aria-live': 'polite' });
    document.body.appendChild(root);
  }
  return root;
}

function dismissToast(node) {
  if (!node || !node.parentNode) return;
  node.parentNode.removeChild(node);
}

export function showToast(type, message, durationMs) {
  const normalizedType = LABELS[type] ? type : 'info';
  const timeout = typeof durationMs === 'number'
    ? durationMs
    : (normalizedType === 'error' ? 6000 : 4200);

  const root = getRoot();
  while (root.children.length >= MAX_TOASTS) {
    root.removeChild(root.firstChild);
  }

  let toastNode;
  const closeBtn = btn('x', 'btn-sm toast-close', () => dismissToast(toastNode));
  closeBtn.setAttribute('aria-label', 'Dismiss notification');

  toastNode = el('div', { className: `toast toast-${normalizedType}`, role: 'status' },
    el('span', { className: 'toast-badge mono', text: LABELS[normalizedType] }),
    el('span', { className: 'toast-msg', text: message ? String(message) : '' }),
    closeBtn
  );

  root.appendChild(toastNode);
  if (timeout > 0) {
    setTimeout(() => dismissToast(toastNode), timeout);
  }
  return toastNode;
}

export const toast = {
  info: (msg, ms) => showToast('info', msg, ms),
  success: (msg, ms) => showToast('success', msg, ms),
  warn: (msg, ms) => showToast('warn', msg, ms),
  error: (msg, ms) => showToast('error', msg, ms)
};
