/**
 * Resilient Server-Sent Events (EventSource) client subscribed to /api/events/stream
 * with automatic exponential reconnect backoff.
 */
export class ArbiterSseClient {
  constructor({ onEvent, onStatusChange }) {
    this.onEvent = onEvent;
    this.onStatusChange = onStatusChange;
    this.source = null;
    this.backoffMs = 1000;
    this.maxBackoffMs = 15000;
    this.reconnectTimer = null;
    this.stopped = false;
  }

  connect() {
    this.stopped = false;
    this.clearReconnectTimer();
    this.closeSource();
    this.emitStatus('CONNECTING');

    const es = new EventSource('/api/events/stream');
    this.source = es;

    es.addEventListener('connected', () => {
      this.backoffMs = 1000;
      this.emitStatus('LIVE');
    });

    es.onopen = () => {
      this.backoffMs = 1000;
      this.emitStatus('LIVE');
    };

    const handleIncoming = (evt) => {
      if (!evt || !evt.data) return;
      try {
        const parsed = JSON.parse(evt.data);
        if (this.onEvent) {
          this.onEvent(parsed);
        }
      } catch {
        // Ignore non-JSON keepalive frames safely.
      }
    };

    es.addEventListener('arbiter-event', handleIncoming);
    es.onmessage = handleIncoming;

    es.onerror = () => {
      if (this.stopped) return;
      this.closeSource();
      this.emitStatus('RECONNECTING');
      const delay = this.backoffMs;
      this.backoffMs = Math.min(this.maxBackoffMs, this.backoffMs * 2);
      this.reconnectTimer = setTimeout(() => this.connect(), delay);
    };
  }

  stop() {
    this.stopped = true;
    this.clearReconnectTimer();
    this.closeSource();
    this.emitStatus('OFFLINE');
  }

  closeSource() {
    if (this.source) {
      this.source.close();
      this.source = null;
    }
  }

  clearReconnectTimer() {
    if (this.reconnectTimer !== null) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }

  emitStatus(status) {
    if (this.onStatusChange) {
      this.onStatusChange(status);
    }
  }
}
