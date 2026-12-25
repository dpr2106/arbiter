import { api } from './api.js';
import { ArbiterSseClient } from './sse.js';

/**
 * Central reactive state store with coalesced SSE-triggered refreshes.
 */
class ControlRoomStore {
  constructor() {
    this.state = {
      health: null,
      metrics: null,
      auditVerify: null,
      agents: [],
      conflicts: [],
      violations: [],
      events: [],
      queueEntries: [],
      mergeRuns: [],
      auditEntries: [],
      sseStatus: 'CONNECTING',
      activeTab: 'overview',
      eventCategory: 'ALL',
      auditFilters: { agentId: '', action: '' },
      demoBusy: false,
      refreshing: false,
      auditVerifying: false,
      lastError: null
    };
    this.listeners = new Set();
    this.refreshTimer = null;
    this.refreshInFlight = false;
    this.sseClient = new ArbiterSseClient({
      onStatusChange: (status) => {
        this.state.sseStatus = status;
        this.notify();
      },
      onEvent: (evt) => {
        this.prependEvent(evt);
        this.scheduleRefresh();
      }
    });
  }

  subscribe(listener) {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  notify() {
    for (const listener of this.listeners) {
      listener(this.state);
    }
  }

  setTab(tabName) {
    this.state.activeTab = tabName;
    this.notify();
  }

  setEventCategory(category) {
    this.state.eventCategory = category;
    this.notify();
  }

  setAuditFilters(filters) {
    this.state.auditFilters = { ...this.state.auditFilters, ...filters };
    this.refreshAuditOnly();
  }

  startSse() {
    this.sseClient.connect();
  }

  prependEvent(evt) {
    if (!evt || !evt.eventId) return;
    if (this.state.events.some((e) => e.eventId === evt.eventId)) return;
    this.state.events = [evt, ...this.state.events].slice(0, 120);
    this.notify();
  }

  scheduleRefresh() {
    if (this.refreshTimer !== null) {
      return;
    }
    this.refreshTimer = setTimeout(() => {
      this.refreshTimer = null;
      this.refreshAll();
    }, 300);
  }

  async refreshAuditOnly() {
    if (this.state.auditVerifying) {
      return this.state.auditVerify;
    }
    this.state.auditVerifying = true;
    this.notify();
    try {
      const [auditVerify, auditEntries] = await Promise.all([
        api.auditVerify(),
        api.auditList({
          agentId: this.state.auditFilters.agentId,
          action: this.state.auditFilters.action
        })
      ]);
      this.state.auditVerify = auditVerify;
      this.state.auditEntries = auditEntries;
      this.state.lastError = null;
      return auditVerify;
    } catch (err) {
      this.state.lastError = err.message;
      throw err;
    } finally {
      this.state.auditVerifying = false;
      this.notify();
    }
  }

  async refreshAll() {
    if (this.refreshInFlight) {
      return;
    }
    this.refreshInFlight = true;
    this.state.refreshing = true;
    this.notify();
    try {
      const [
        health,
        metrics,
        auditVerify,
        agents,
        conflicts,
        violations,
        events,
        queueEntries,
        mergeRuns,
        auditEntries
      ] = await Promise.all([
        api.health(),
        api.metrics(),
        api.auditVerify(),
        api.agents(),
        api.conflicts(),
        api.violations(),
        api.events(100),
        api.mergeQueue(),
        api.mergeRuns(15),
        api.auditList({
          agentId: this.state.auditFilters.agentId,
          action: this.state.auditFilters.action
        })
      ]);

      this.state.health = health;
      this.state.metrics = metrics;
      this.state.auditVerify = auditVerify;
      this.state.agents = agents;
      this.state.conflicts = conflicts;
      this.state.violations = violations;
      this.state.events = events;
      this.state.queueEntries = queueEntries;
      this.state.mergeRuns = mergeRuns;
      this.state.auditEntries = auditEntries;
      this.state.lastError = null;
    } catch (err) {
      this.state.lastError = err.message;
      throw err;
    } finally {
      this.refreshInFlight = false;
      this.state.refreshing = false;
      this.notify();
    }
  }
}

export const store = new ControlRoomStore();
