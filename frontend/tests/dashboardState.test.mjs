import assert from "node:assert/strict";
import test from "node:test";
import {
  createLatestRequestGate,
  mergeCommandRecords,
  satelliteConnectionLabel,
  tcpSessionLabel,
  telemetryFreshnessLabel,
} from "../src/dashboardState.ts";

const command = (status, overrides = {}) => ({
  commandId: "cmd-1",
  satelliteId: "SAT-01",
  command: "CONFIG_UPDATE",
  status,
  ackStatus: null,
  requestedAt: "2026-11-15T11:00:00Z",
  completedAt: null,
  error: null,
  ...overrides,
});

test("a stale dashboard refresh cannot commit after a newer refresh starts", () => {
  const gate = createLatestRequestGate();
  const slowRequest = gate.begin();
  const fastRequest = gate.begin();

  assert.equal(gate.isLatest(fastRequest), true);
  assert.equal(gate.isLatest(slowRequest), false);
});

test("terminal command status cannot regress to PENDING and a late ACK reconciles TIMEOUT", () => {
  const timedOut = mergeCommandRecords([command("PENDING")], [command("TIMEOUT", { error: "ACK timeout" })]);
  const afterStaleRefresh = mergeCommandRecords(timedOut, [command("PENDING")]);
  assert.equal(afterStaleRefresh[0].status, "TIMEOUT");

  const afterLateAck = mergeCommandRecords(afterStaleRefresh, [command("ACKNOWLEDGED", {
    ackStatus: "SUCCESS",
    completedAt: "2026-11-15T11:00:10Z",
    error: null,
  })]);
  assert.equal(afterLateAck[0].status, "ACKNOWLEDGED");
  assert.equal(mergeCommandRecords(afterLateAck, [command("PENDING")])[0].status, "ACKNOWLEDGED");
});

test("OFFLINE registration is not labeled as an active TCP session", () => {
  assert.equal(tcpSessionLabel(true, "OFFLINE"), "TCP SESSION REGISTERED · OFFLINE");
  assert.equal(tcpSessionLabel(true, "OFFLINE", true), "TCP SESSION RECOVERING · OFFLINE");
  assert.equal(tcpSessionLabel(true, "ONLINE", true), "TCP SESSION RECOVERING");
  assert.equal(tcpSessionLabel(true, "DEGRADED"), "TCP SESSION REGISTERED");
  assert.equal(tcpSessionLabel(false, "OFFLINE"), "NO TCP SESSION");
});

test("device status preserves OFFLINE, PAUSED, DEGRADED and ONLINE distinctions", () => {
  assert.equal(satelliteConnectionLabel(true, "OFFLINE"), "OFFLINE");
  assert.equal(satelliteConnectionLabel(true, "OFFLINE", true), "RECOVERING · OFFLINE");
  assert.equal(satelliteConnectionLabel(true, "ONLINE", true), "RECOVERING · ONLINE");
  assert.equal(satelliteConnectionLabel(true, "PAUSED"), "PAUSED");
  assert.equal(satelliteConnectionLabel(true, "DEGRADED"), "DEGRADED");
  assert.equal(satelliteConnectionLabel(true, "ONLINE"), "ONLINE");
  assert.equal(satelliteConnectionLabel(false, "OFFLINE"), "OFFLINE");
});

test("telemetry panels call connected streams stale when their latest reading is stale", () => {
  assert.equal(telemetryFreshnessLabel(true, true, false), "STALE");
  assert.equal(telemetryFreshnessLabel(true, true, true), "LIVE");
  assert.equal(telemetryFreshnessLabel(false, true, true), "FRESH · POLLING");
  assert.equal(telemetryFreshnessLabel(true, false, false), "WAITING");
});
