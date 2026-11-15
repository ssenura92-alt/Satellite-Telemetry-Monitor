import assert from "node:assert/strict";
import test from "node:test";
import {
  mergeTelemetrySamples,
  selectTelemetrySamples,
  telemetrySampleFromEvent,
  telemetryValues,
} from "../src/telemetryHistory.ts";

const sample = (satelliteId, timestamp, temperature) => ({
  satelliteId,
  timestamp,
  temperature,
  battery: 80,
  altitude: 410,
  velocity: 7.1,
  signalStrength: 65,
});

test("historical samples load in time order and live SSE readings append without duplicates", () => {
  const first = sample("SAT-01", "2026-11-14T10:00:00.000Z", 21);
  const second = sample("SAT-01", "2026-11-14T10:00:01.000Z", 22);
  const history = mergeTelemetrySamples([], [second, first], "SAT-01");
  assert.deepEqual(history.map((reading) => reading.temperature), [21, 22]);

  const duplicateEvent = telemetrySampleFromEvent({ type: "telemetry", satelliteId: "SAT-01", data: first }, "SAT-01");
  const nextEvent = telemetrySampleFromEvent({ type: "telemetry", satelliteId: "SAT-01", data: sample("SAT-01", "2026-11-14T10:00:02.000Z", 23) }, "SAT-01");
  assert.ok(duplicateEvent);
  assert.ok(nextEvent);
  const updated = mergeTelemetrySamples(history, [duplicateEvent, nextEvent], "SAT-01");
  assert.deepEqual(telemetryValues(updated, "temperature"), [21, 22, 23]);
  assert.equal(updated.length, 3);
});

test("telemetry history filters samples by selected satellite and time range", () => {
  const now = Date.parse("2026-11-14T10:00:10.000Z");
  const samples = [
    sample("SAT-01", "2026-11-14T10:00:00.000Z", 21),
    sample("SAT-01", "2026-11-14T10:00:08.000Z", 22),
    sample("SAT-02", "2026-11-14T10:00:09.000Z", 23),
  ];
  const selected = selectTelemetrySamples(samples, "SAT-01", 5_000, now);
  assert.deepEqual(selected.map((reading) => reading.temperature), [22]);
  assert.equal(telemetrySampleFromEvent({ type: "telemetry", satelliteId: "SAT-02", data: samples[2] }, "SAT-01"), null);
});
