/**
 * Thin typed REST client for Arbiter's Spring Boot endpoints.
 */

const DEFAULT_TIMEOUT_MS = 15000;
const LONG_TIMEOUT_MS = 120000;

async function request(path, options = {}, timeoutMs = DEFAULT_TIMEOUT_MS) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const response = await fetch(path, {
      ...options,
      signal: controller.signal,
      headers: {
        ...(options.body ? { 'Content-Type': 'application/json' } : {}),
        ...(options.headers || {})
      }
    });

    const contentType = response.headers.get('content-type') || '';
    const isJson = contentType.includes('application/json');
    const text = await response.text();
    const payload = isJson && text ? JSON.parse(text) : text;

    if (!response.ok) {
      const msg = (payload && typeof payload === 'object' && payload.message)
        ? payload.message
        : `HTTP ${response.status}: ${typeof payload === 'string' && payload ? payload : response.statusText}`;
      const error = new Error(msg);
      error.status = response.status;
      throw error;
    }
    return payload;
  } catch (err) {
    if (err.name === 'AbortError') {
      throw new Error(`Request timed out after ${Math.round(timeoutMs / 1000)}s`);
    }
    throw err;
  } finally {
    clearTimeout(timer);
  }
}

function withQuery(path, params = {}) {
  const search = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== null && v !== undefined && String(v).trim() !== '') {
      search.set(k, String(v));
    }
  }
  const qs = search.toString();
  return qs ? `${path}?${qs}` : path;
}

export const api = {
  health: () => request('/api/health'),
  metrics: (repoPath) => request(withQuery('/api/metrics', { repoPath })),
  agents: () => request('/api/agents'),
  freezeAgent: (agentId) => request(`/api/agents/${encodeURIComponent(agentId)}/freeze`, { method: 'POST', body: '{}' }),
  resumeAgent: (agentId) => request(`/api/agents/${encodeURIComponent(agentId)}/resume`, { method: 'POST', body: '{}' }),
  completeAgent: (agentId) => request(`/api/agents/${encodeURIComponent(agentId)}/complete`, { method: 'POST', body: '{}' }),
  conflicts: (status) => request(withQuery('/api/conflicts', { status })),
  resolveConflict: (conflictId, strategy = 'MARK_RESOLVED') => request(
    `/api/conflicts/${encodeURIComponent(conflictId)}/resolve`,
    { method: 'POST', body: JSON.stringify({ strategy }) }
  ),
  violations: (status) => request(withQuery('/api/violations', { status })),
  resolveViolation: (violationId, action) => request(
    `/api/violations/${encodeURIComponent(violationId)}/resolve`,
    { method: 'POST', body: JSON.stringify({ action }) }
  ),
  events: (limit = 80) => request(withQuery('/api/events', { limit })),
  mergeQueue: (repoPath, baseBranch) => request(withQuery('/api/merge-queue', { repoPath, baseBranch })),
  cancelMergeEntry: (entryId) => request(`/api/merge-queue/${encodeURIComponent(entryId)}/cancel`, { method: 'POST', body: '{}' }),
  runMergeQueue: (repoPath, baseBranch = 'main', verifyCommand = null) => request(
    '/api/merge-queue/run',
    { method: 'POST', body: JSON.stringify({ repoPath, baseBranch, verifyCommand }) },
    LONG_TIMEOUT_MS
  ),
  mergeRuns: (limit = 15) => request(withQuery('/api/merge-queue/runs', { limit })),
  auditList: (params = {}) => request(withQuery('/api/audit', { limit: 100, ...params })),
  auditVerify: () => request('/api/audit/verify'),
  incidentReport: (format = 'markdown', limit = 50) => request(withQuery('/api/reports/incident', { format, limit })),
  mcpConfig: () => request('/api/mcp/config'),
  demoStart: (scenario = 'line') => request(withQuery('/api/demo/start', { scenario }), { method: 'POST', body: '{}' }, LONG_TIMEOUT_MS),
  demoReset: () => request('/api/demo/reset', { method: 'POST', body: '{}' }, LONG_TIMEOUT_MS)
};
