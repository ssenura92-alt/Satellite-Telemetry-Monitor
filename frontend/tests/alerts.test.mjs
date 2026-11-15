import assert from "node:assert/strict";
import test from "node:test";
import { api, subscribeToEvents } from "../src/api.ts";

test("Clear Alerts sends DELETE to the backend and returns its confirmation", async () => {
  const previousFetch = globalThis.fetch;
  let request;
  globalThis.fetch = async (url, init) => {
    request = { url, init };
    return new Response(JSON.stringify({ cleared: true, clearedAt: "2026-11-15T00:00:00Z" }), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  };
  try {
    const result = await api.clearAlerts();
    assert.equal(request.url, "/api/v1/alerts");
    assert.equal(request.init.method, "DELETE");
    assert.deepEqual(result, { cleared: true, clearedAt: "2026-11-15T00:00:00Z" });
  } finally {
    globalThis.fetch = previousFetch;
  }
});

test("Clear Alerts surfaces backend errors", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async () => new Response(JSON.stringify({ error: { message: "Alert clearing failed" } }), {
    status: 500,
    headers: { "content-type": "application/json" },
  });
  try {
    await assert.rejects(api.clearAlerts(), /Alert clearing failed/);
  } finally {
    globalThis.fetch = previousFetch;
  }
});

test("SSE subscription forwards alert-cleared updates to every connected dashboard", () => {
  const originalDescriptor = Object.getOwnPropertyDescriptor(globalThis, "EventSource");
  let source;
  class FakeEventSource {
    constructor(url) {
      this.url = url;
      this.listeners = new Map();
      source = this;
    }
    addEventListener(type, callback) { this.listeners.set(type, callback); }
    close() { this.closed = true; }
    emit(type, event) { this.listeners.get(type)?.({ data: JSON.stringify(event) }); }
  }
  Object.defineProperty(globalThis, "EventSource", { configurable: true, writable: true, value: FakeEventSource });
  try {
    const received = [];
    const close = subscribeToEvents((type, event) => received.push({ type, event }), () => {});
    source.emit("alerts-cleared", { type: "alerts-cleared", satelliteId: null, data: { cleared: true } });
    assert.equal(source.url, "/api/v1/stream");
    assert.equal(received.length, 1);
    assert.equal(received[0].type, "alerts-cleared");
    assert.deepEqual(received[0].event.data, { cleared: true });
    close();
    assert.equal(source.closed, true);
  } finally {
    if (originalDescriptor) Object.defineProperty(globalThis, "EventSource", originalDescriptor);
    else delete globalThis.EventSource;
  }
});
