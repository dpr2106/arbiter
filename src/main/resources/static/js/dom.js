/**
 * XSS-safe DOM helper utilities.
 * Never assigns untrusted or backend strings into innerHTML.
 */

export function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  if (attrs) {
    for (const [key, val] of Object.entries(attrs)) {
      if (val === null || val === undefined || val === false) {
        continue;
      }
      if (key === 'className') {
        node.className = val;
      } else if (key === 'text') {
        node.textContent = String(val);
      } else if (key.startsWith('on') && typeof val === 'function') {
        node.addEventListener(key.slice(2).toLowerCase(), val);
      } else if (key === 'dataset' && typeof val === 'object') {
        for (const [dk, dv] of Object.entries(val)) {
          if (dv !== null && dv !== undefined) {
            node.dataset[dk] = String(dv);
          }
        }
      } else if (val === true) {
        node.setAttribute(key, '');
      } else {
        node.setAttribute(key, String(val));
      }
    }
  }
  for (const child of children) {
    appendChild(node, child);
  }
  return node;
}

function appendChild(parent, child) {
  if (child === null || child === undefined || child === false) {
    return;
  }
  if (Array.isArray(child)) {
    for (const item of child) {
      appendChild(parent, item);
    }
    return;
  }
  if (child instanceof Node) {
    parent.appendChild(child);
  } else {
    parent.appendChild(document.createTextNode(String(child)));
  }
}

export function clear(node) {
  while (node.firstChild) {
    node.removeChild(node.firstChild);
  }
}

export function btn(label, className, onClick, disabled = false) {
  return el('button', {
    type: 'button',
    className: className ? `btn ${className}` : 'btn',
    disabled,
    onClick,
    text: label
  });
}

const OK_STATUSES = new Set([
  'UP', 'ACTIVE', 'MERGED', 'VALID', 'ALLOWED', 'PASS', 'COMPLETED', 'RESOLVED'
]);
const WARN_STATUSES = new Set([
  'WARN', 'QUEUED', 'VERIFYING', 'DISMISSED', 'PARTIAL', 'CANCELLED', 'OPEN', 'MEDIUM'
]);
const DANGER_STATUSES = new Set([
  'BLOCKED', 'FROZEN', 'TAMPERED', 'FAIL', 'FAILED', 'FAILED_VERIFICATION',
  'INTERACTION_FAILURE', 'CONFLICT', 'CRITICAL', 'HIGH', 'BLOCK', 'FREEZE', 'SIGNATURE_DRIFT'
]);

export function badge(statusText, explicitTone = null) {
  const label = statusText ? String(statusText) : '-';
  const upper = label.toUpperCase();
  let tone = explicitTone;
  if (!tone) {
    if (OK_STATUSES.has(upper)) tone = 'badge-ok';
    else if (DANGER_STATUSES.has(upper)) tone = 'badge-danger';
    else if (WARN_STATUSES.has(upper)) tone = 'badge-warn';
    else tone = 'badge-info';
  }
  return el('span', { className: `badge ${tone}`, text: label });
}

export function truncateHash(hash, maxLen = 12) {
  if (!hash) return '-';
  const str = String(hash);
  if (str.length <= maxLen) return str;
  return str.slice(0, maxLen) + '...';
}

export function formatTime(isoString) {
  if (!isoString) return '-';
  const d = new Date(isoString);
  if (Number.isNaN(d.getTime())) return String(isoString);
  return d.toLocaleTimeString([], { hour12: false, hour: '2-digit', minute: '2-digit', second: '2-digit' });
}

export function renderTable(headers, rows, emptyMessage = 'No records available.') {
  if (!rows || rows.length === 0) {
    return el('div', { className: 'empty-state', text: emptyMessage });
  }
  const thead = el('thead', {},
    el('tr', {}, headers.map((h) => el('th', { text: h })))
  );
  const tbody = el('tbody', {},
    rows.map((cells) => el('tr', {}, cells.map((cell) => el('td', {}, cell))))
  );
  return el('table', { className: 'data-table' }, thead, tbody);
}
