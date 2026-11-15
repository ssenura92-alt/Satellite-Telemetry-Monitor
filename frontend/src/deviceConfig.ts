export const satelliteIdOptions = ["SAT-01", "SAT-02", "SAT-03"] as const;

export type SatelliteId = (typeof satelliteIdOptions)[number];

export type SatelliteDeviceConfiguration = {
  satelliteId: SatelliteId;
};

const storageKey = "satellite-telemetry-monitor.satellite-id.v1";

export function isSatelliteId(value: unknown): value is SatelliteId {
  return typeof value === "string" && satelliteIdOptions.includes(value as SatelliteId);
}

export function loadSatelliteIdentity(storage: Pick<Storage, "getItem"> = window.localStorage): SatelliteId | null {
  try {
    const value: unknown = JSON.parse(storage.getItem(storageKey) ?? "null");
    return isSatelliteId(value) ? value : null;
  } catch {
    return null;
  }
}

export function saveSatelliteIdentity(satelliteId: SatelliteId, storage: Pick<Storage, "setItem"> = window.localStorage) {
  if (!isSatelliteId(satelliteId)) throw new Error("Choose SAT-01, SAT-02 or SAT-03.");
  storage.setItem(storageKey, JSON.stringify(satelliteId));
}

export function resetSatelliteIdentity(storage: Pick<Storage, "removeItem"> = window.localStorage) {
  storage.removeItem(storageKey);
}

export function isAssignedSatelliteEvent(
  satelliteId: SatelliteId,
  event: { satelliteId?: string | null },
) {
  return event.satelliteId === satelliteId;
}
