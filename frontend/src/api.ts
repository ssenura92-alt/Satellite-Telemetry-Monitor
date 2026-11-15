export type TelemetryMode = "MANUAL" | "SIMULATION";

export type SatelliteConfiguration = {
  telemetryIntervalMs: number;
  heartbeatIntervalMs: number;
  minimumTemperature: number;
  maximumTemperature: number;
  simulatedBatteryLevel: number;
  simulatedSignalStrength: number;
  telemetryMode: TelemetryMode;
};

export type ManualTelemetryValues = Pick<TelemetrySample, "temperature" | "battery" | "altitude" | "velocity" | "signalStrength">;

export type TelemetrySample = {
  timestamp: string;
  satelliteId: string;
  temperature: number;
  battery: number;
  altitude: number;
  velocity: number;
  signalStrength: number;
};

export type SatelliteView = {
  id: string;
  connected: boolean;
  online: boolean;
  status: "ONLINE" | "DEGRADED" | "PAUSED" | "OFFLINE";
  recovering: boolean;
  telemetryPaused: boolean;
  telemetryFresh: boolean;
  heartbeatFresh: boolean;
  remoteAddress: string | null;
  lastSeenAt: string | null;
  lastTelemetryAt: string | null;
  lastHeartbeatAt: string | null;
  latestTelemetry: TelemetrySample | null;
  configuration: SatelliteConfiguration;
};

export type AlertRecord = {
  id: string;
  satelliteId: string;
  type: string;
  severity: string;
  message: string;
  status: string;
  createdAt: string;
};

export type ClearAlertsResult = {
  cleared: boolean;
  clearedAt: string;
};

export type EventRecord = {
  eventId?: string;
  type: string;
  satelliteId: string | null;
  timestamp?: string;
  createdAt?: string;
  data?: unknown;
  severity?: string;
  message?: string;
};

export type CommandRecord = {
  commandId: string;
  satelliteId: string;
  command: string;
  status: "PENDING" | "ACKNOWLEDGED" | "FAILED" | "TIMEOUT";
  ackStatus: string | null;
  requestedAt: string;
  completedAt: string | null;
  error: string | null;
};

export type StationConfiguration = {
  stationId: string;
  location: string;
  tcpPort: number;
  udpPort: number;
  offlineTimeoutMs: number;
  defaultTelemetryIntervalMs: number;
  defaultHeartbeatIntervalMs: number;
};

export type Dashboard = {
  station: StationConfiguration;
  counts: {
    registered: number;
    online: number;
    warning: number;
    offline: number;
    activeAlerts: number;
  };
  lastTelemetryAt: string | null;
  satellites: SatelliteView[];
};

const apiBase = "/api/v1";

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(`${apiBase}${path}`, {
    ...init,
    headers: { ...(init?.body ? { "Content-Type": "application/json" } : {}), ...init?.headers },
  });
  const body: unknown = await response.json().catch(() => null);
  if (!response.ok) {
    const message = (body as { error?: { message?: string } } | null)?.error?.message;
    throw new Error(message || `Request failed (${response.status})`);
  }
  if (body === null) throw new Error("The API returned an empty response");
  return body as T;
}

export const api = {
  dashboard: () => request<Dashboard>("/dashboard"),
  alerts: () => request<{ alerts: AlertRecord[] }>("/alerts?limit=1000"),
  clearAlerts: () => request<ClearAlertsResult>("/alerts", { method: "DELETE" }),
  events: () => request<{ events: EventRecord[] }>("/events?limit=1000"),
  commands: () => request<{ commands: CommandRecord[] }>("/commands"),
  stationConfiguration: () => request<StationConfiguration>("/configuration"),
  satellites: () => request<{ satellites: SatelliteView[] }>("/satellites"),
  satellite: (id: string) => request<{ satellite: SatelliteView }>(`/satellites/${encodeURIComponent(id)}`),
  satelliteConfiguration: (id: string) =>
    request<{ configuration: SatelliteConfiguration }>(`/satellites/${encodeURIComponent(id)}/configuration`),
  telemetry: (id: string, limit = 1000, parameter?: string) => {
    const query = new URLSearchParams({ limit: String(limit) });
    if (parameter) query.set("parameter", parameter);
    return request<{ satelliteId: string; samples: TelemetrySample[] }>(
      `/satellites/${encodeURIComponent(id)}/telemetry?${query}`,
    );
  },
  updateStationConfiguration: (configuration: StationConfiguration) =>
    request<{ configuration: StationConfiguration; restartRequired: boolean }>("/configuration", {
      method: "PUT",
      body: JSON.stringify(configuration),
    }),
  updateSatelliteConfiguration: (id: string, configuration: SatelliteConfiguration) =>
    request<{ command: CommandRecord; requestedConfig: SatelliteConfiguration }>(
      `/satellites/${encodeURIComponent(id)}/configuration`,
      { method: "PUT", body: JSON.stringify(configuration) },
    ),
  submitManualTelemetry: (id: string, telemetry: ManualTelemetryValues) =>
    request<{ command: CommandRecord }>(`/satellites/${encodeURIComponent(id)}/telemetry/manual`, {
      method: "POST",
      body: JSON.stringify(telemetry),
    }),
  startSatelliteSimulation: (id: string) =>
    request<{ satelliteId: string; running: boolean }>(`/simulations/${encodeURIComponent(id)}`, { method: "POST" }),
  stopSatelliteSimulation: (id: string) =>
    request<{ satelliteId: string; running: boolean }>(`/simulations/${encodeURIComponent(id)}`, { method: "DELETE" }),
  submitCommand: (id: string, command: string) =>
    request<{ command: CommandRecord }>(`/satellites/${encodeURIComponent(id)}/commands`, {
      method: "POST",
      body: JSON.stringify({ command }),
    }),
  command: (id: string) =>
    request<{ command: CommandRecord }>(`/commands/${encodeURIComponent(id)}`),
};

export function subscribeToEvents(onEvent: (type: string, event: EventRecord) => void, onConnection: (connected: boolean) => void) {
  const source = new EventSource(`${apiBase}/stream`);
  source.onopen = () => onConnection(true);
  source.onerror = () => onConnection(false);
  for (const type of ["satellite", "telemetry", "heartbeat", "offline", "alert", "alerts-cleared", "command", "configuration"]) {
    source.addEventListener(type, (message) => {
      try {
        onEvent(type, { ...(JSON.parse((message as MessageEvent<string>).data) as EventRecord), type });
      } catch {
        onEvent(type, { type, satelliteId: null });
      }
    });
  }
  return () => source.close();
}
