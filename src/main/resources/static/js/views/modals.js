import { api } from '../api.js';
import { btn, clear, el } from '../dom.js';
import { toast } from '../toast.js';

let previouslyFocusedElement = null;

export function isModalOpen() {
  const root = document.getElementById('modal-root');
  return Boolean(root && !root.classList.contains('hidden'));
}

export function closeModal() {
  const root = document.getElementById('modal-root');
  if (root) {
    clear(root);
    root.classList.add('hidden');
  }
  const restoreTarget = previouslyFocusedElement;
  previouslyFocusedElement = null;
  if (restoreTarget && typeof restoreTarget.focus === 'function' && restoreTarget.isConnected) {
    restoreTarget.focus();
  }
}

function showModal(title, headerTools, bodyContent) {
  const activeBefore = document.activeElement;
  closeModal();
  previouslyFocusedElement = activeBefore;

  const root = document.getElementById('modal-root');
  if (!root) return;

  const closeButton = btn('Close', 'btn-sm', closeModal);
  const tools = el('div', { className: 'panel-tools' }, ...(headerTools || []), closeButton);

  const card = el('div', {
    className: 'modal-card',
    role: 'dialog',
    'aria-modal': 'true',
    'aria-label': title,
    onClick: (e) => e.stopPropagation()
  },
  el('div', { className: 'modal-header' },
    el('span', { className: 'panel-title', text: title }),
    tools
  ),
  el('div', { className: 'modal-body' }, bodyContent));

  const backdrop = el('div', { className: 'modal-backdrop', onClick: closeModal }, card);
  root.appendChild(backdrop);
  root.classList.remove('hidden');
  closeButton.focus();
}

function triggerDownload(filename, content, mimeType) {
  const blob = new Blob([content], { type: mimeType });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  document.body.appendChild(link);
  link.click();
  document.body.removeChild(link);
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export async function openReportModal() {
  const preview = el('pre', { className: 'code-preview', text: 'Generating incident post-mortem report...' });
  let cachedMarkdown = '';

  const downloadMdBtn = btn('Download .md', 'btn-sm btn-primary', () => {
    if (cachedMarkdown) {
      triggerDownload('arbiter-incident-report.md', cachedMarkdown, 'text/markdown;charset=utf-8');
      toast.success('Downloaded arbiter-incident-report.md');
    }
  }, true);

  const downloadJsonBtn = btn('Download .json', 'btn-sm', async () => {
    downloadJsonBtn.disabled = true;
    try {
      const reportJson = await api.incidentReport('json', 100);
      triggerDownload('arbiter-incident-report.json', JSON.stringify(reportJson, null, 2), 'application/json;charset=utf-8');
      toast.success('Downloaded arbiter-incident-report.json');
    } catch (err) {
      preview.textContent = `Failed to download JSON report: ${err.message}`;
      toast.error(err.message || 'Failed to download JSON report');
    } finally {
      downloadJsonBtn.disabled = false;
    }
  });

  showModal('Incident Post-Mortem Report', [downloadMdBtn, downloadJsonBtn], preview);

  try {
    const markdown = await api.incidentReport('markdown', 50);
    cachedMarkdown = typeof markdown === 'string' ? markdown : JSON.stringify(markdown, null, 2);
    preview.textContent = cachedMarkdown;
    downloadMdBtn.disabled = false;
  } catch (err) {
    preview.textContent = `Failed to load incident report: ${err.message}`;
    toast.error(err.message || 'Failed to load incident report');
  }
}

export async function openMcpModal() {
  const preview = el('pre', { className: 'code-preview', text: 'Loading MCP client configuration...' });
  let formattedConfig = '';

  const copyBtn = btn('Copy JSON', 'btn-sm btn-primary', async () => {
    if (!formattedConfig) return;
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        await navigator.clipboard.writeText(formattedConfig);
        toast.success('Copied MCP configuration JSON to clipboard.');
      } else {
        toast.warn('Clipboard API unavailable in this browser context.');
      }
      copyBtn.textContent = 'Copied!';
      setTimeout(() => { copyBtn.textContent = 'Copy JSON'; }, 1500);
    } catch {
      copyBtn.textContent = 'Copy manually below';
      toast.warn('Copy blocked by browser; copy manually from preview.');
    }
  }, true);

  showModal('Native MCP Server Configuration', [copyBtn], preview);

  try {
    const config = await api.mcpConfig();
    formattedConfig = JSON.stringify(config, null, 2);
    preview.textContent = formattedConfig;
    copyBtn.disabled = false;
  } catch (err) {
    preview.textContent = `Failed to load MCP configuration: ${err.message}`;
    toast.error(err.message || 'Failed to load MCP configuration');
  }
}
