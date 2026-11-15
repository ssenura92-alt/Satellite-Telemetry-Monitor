import type { CommandRecord, SatelliteView } from "./api";

export function mergeCommandRecords(current: CommandRecord[], incoming: CommandRecord[]): CommandRecord[] {
  const byId = new Map(current.map((record) => [record.commandId, record]));
  for (const record of incoming) {
    const previous = byId.get(record.commandId);
    byId.set(record.commandId, previous ? latestCommandVersion(previous, record) : record);
  }
  return [...byId.values()]
    .sort((left, right) => Date.parse(right.requestedAt) - Date.parse(left.requestedAt))
    .slice(0, 1000);
}

export function latestCommandVersion(current: CommandRecord, incoming: CommandRecord): CommandRecord {
  if (current.status === "ACKNOWLEDGED" || current.status === "FAILED") return current;
  if (current.status === "TIMEOUT" && incoming.status === "PENDING") return current;
  return incoming;
}

export function telemetryFreshnessLabel(
  streamConnected: boolean,
  hasSample: boolean,
  telemetryFresh: boolean,
): string {
  if (!hasSample) return "WAITING";
  if (!telemetryFresh) return "STALE";
  return streamConnected ? "LIVE" : "FRESH · POLLING";
}

export function tcpSessionLabel(connected: boolean | undefined, status: SatelliteView["status"] | undefined,
  recovering = false): string {
  if (!connected) return "NO TCP SESSION";
  if (recovering) return status === "OFFLINE" ? "TCP SESSION RECOVERING · OFFLINE" : "TCP SESSION RECOVERING";
  if (status === "OFFLINE") return "TCP SESSION REGISTERED · OFFLINE";
  return "TCP SESSION REGISTERED";
}

export function satelliteConnectionLabel(connected: boolean | undefined, status: SatelliteView["status"] | undefined,
  recovering = false): string {
  if (recovering) return status === "OFFLINE" ? "RECOVERING · OFFLINE" : `RECOVERING · ${status ?? "UNKNOWN"}`;
  if (status === "OFFLINE") return "OFFLINE";
  if (!connected || !status) return "DISCONNECTED";
  return status;
}

export function createLatestRequestGate() {
  let latestRequest = 0;
  return {
    begin: () => ++latestRequest,
    isLatest: (request: number) => request === latestRequest,
  };
}
