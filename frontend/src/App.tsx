import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent, type ReactNode } from "react";
import {
  api,
  subscribeToEvents,
  type AlertRecord,
  type CommandRecord,
  type Dashboard,
  type EventRecord,
  type ManualTelemetryValues,
  type SatelliteConfiguration,
  type SatelliteView,
  type TelemetrySample,
  type StationConfiguration,
} from "./api";
import SatelliteDeviceApp from "./SatelliteDeviceApp";
import { mergeTelemetrySamples, selectTelemetrySamples, telemetrySampleFromEvent, telemetryValues } from "./telemetryHistory";
import { createLatestRequestGate, latestCommandVersion, mergeCommandRecords, tcpSessionLabel, telemetryFreshnessLabel } from "./dashboardState";

type Page =
  | "overview"
  | "satellites"
  | "telemetry"
  | "alerts"
  | "commands"
  | "configuration"
  | "logs";
type Satellite = {
  id: string;
  status: "online" | "warning" | "offline";
  battery: number | null;
  temp: number | null;
  altitude: number | null;
  velocity: number | null;
  signal: number | null;
  heartbeat: string;
  telemetryFresh: boolean;
  heartbeatFresh: boolean;
  operatingStatus: SatelliteView["status"];
  orbit: string;
  connected: boolean;
  online: boolean;
  recovering: boolean;
  telemetryPaused: boolean;
  remoteAddress: string | null;
  lastHeartbeatAt: string | null;
  configuration: SatelliteConfiguration;
};

type UiAlert = {
  id: string;
  level: string;
  sat: string;
  title: string;
  detail: string;
  time: string;
  status: string;
  createdAt: string;
};

const defaultSatelliteConfiguration: SatelliteConfiguration = {
  telemetryIntervalMs: 1000,
  heartbeatIntervalMs: 2000,
  minimumTemperature: 20,
  maximumTemperature: 80,
  simulatedBatteryLevel: 80,
  simulatedSignalStrength: 75,
  telemetryMode: "MANUAL",
};

function relativeTime(timestamp: string | null | undefined) {
  if (!timestamp) return "No heartbeat received";
  const seconds = Math.max(0, Math.floor((Date.now() - new Date(timestamp).getTime()) / 1000));
  if (seconds < 60) return `${seconds} sec ago`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)} min ago`;
  return `${Math.floor(seconds / 3600)} hr ago`;
}

function displayNumber(value: number | null | undefined, digits = 1) {
  return value == null || !Number.isFinite(value) ? "—" : value.toFixed(digits);
}

function toSatellite(view: SatelliteView): Satellite {
  const telemetry = view.latestTelemetry;
  const status = view.status === "OFFLINE"
    ? "offline"
    : view.status === "DEGRADED" || view.status === "PAUSED" || (telemetry && (telemetry.battery < 35 || telemetry.temperature > 70))
      ? "warning"
      : "online";
  return {
    id: view.id,
    status,
    battery: telemetry?.battery ?? null,
    temp: telemetry?.temperature ?? null,
    altitude: telemetry?.altitude ?? null,
    velocity: telemetry?.velocity ?? null,
    signal: telemetry?.signalStrength ?? null,
    heartbeat: relativeTime(view.lastHeartbeatAt),
    telemetryFresh: view.telemetryFresh,
    heartbeatFresh: view.heartbeatFresh,
    operatingStatus: view.status,
    orbit: "Orbit telemetry unavailable",
    connected: view.connected,
    online: view.online,
    recovering: view.recovering,
    telemetryPaused: view.telemetryPaused,
    remoteAddress: view.remoteAddress,
    lastHeartbeatAt: view.lastHeartbeatAt,
    configuration: view.configuration ?? defaultSatelliteConfiguration,
  };
}

function toUiAlert(alert: AlertRecord): UiAlert {
  return {
    id: alert.id,
    level: alert.severity.toLowerCase(),
    sat: alert.satelliteId,
    title: alert.type.replace(/_/g, " "),
    detail: alert.message,
    time: new Date(alert.createdAt).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }),
    status: alert.status,
    createdAt: alert.createdAt,
  };
}

function toUiEvent(event: EventRecord): UiAlert {
  const timestamp = event.timestamp ?? event.createdAt ?? "";
  const severity = event.type.toLowerCase().includes("offline")
    ? "critical" : event.severity?.toLowerCase() ?? "info";
  const message = typeof event.message === "string" ? event.message
    : typeof event.data === "string" ? event.data
      : event.data == null ? event.type.replace(/_/g, " ") : JSON.stringify(event.data);
  return {
    id: event.eventId ?? `${timestamp}-${event.satelliteId ?? "station"}-${event.type}`,
    level: severity,
    sat: event.satelliteId ?? "Station",
    title: event.type.replace(/_/g, " "),
    detail: message,
    time: timestamp ? new Date(timestamp).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }) : "—",
    status: "Recorded",
    createdAt: timestamp,
  };
}

function exportCsv(filename: string, headers: string[], rows: Array<Array<string | number | null | undefined>>) {
  const csv = [headers, ...rows].map((row) => row.map((value) => `"${String(value ?? "").replace(/"/g, '""')}"`).join(",")).join("\r\n");
  const url = URL.createObjectURL(new Blob([csv], { type: "text/csv;charset=utf-8" }));
  const link = document.createElement("a");
  link.href = url;
  link.download = filename;
  link.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 0);
}

function useTelemetryHistory(satelliteId: string, refreshKey: number) {
  const [samples, setSamples] = useState<TelemetrySample[]>([]);
  const [error, setError] = useState("");
  useEffect(() => {
    if (!satelliteId) {
      setSamples([]);
      setError("");
      return;
    }
    let active = true;
    api.telemetry(satelliteId, 1000).then((result) => {
      if (active) {
        setSamples((current) => mergeTelemetrySamples(current, result.samples, satelliteId));
        setError("");
      }
    }).catch((reason: unknown) => {
      if (active) setError(reason instanceof Error ? reason.message : "Telemetry request failed");
    });
    return () => { active = false; };
  }, [satelliteId, refreshKey]);
  useEffect(() => {
    if (!satelliteId) return;
    const closeStream = subscribeToEvents((type, event) => {
      if (type !== "telemetry") return;
      const sample = telemetrySampleFromEvent(event, satelliteId);
      if (sample) setSamples((current) => mergeTelemetrySamples(current, [sample], satelliteId));
    }, () => {});
    return closeStream;
  }, [satelliteId]);
  return { samples, error };
}

const navItems: { key: Page; label: string; icon: string }[] = [
  { key: "overview", label: "Overview", icon: "grid" },
  { key: "satellites", label: "Satellites", icon: "satellite" },
  { key: "telemetry", label: "Telemetry", icon: "pulse" },
  { key: "alerts", label: "Alerts & Events", icon: "alert" },
  { key: "commands", label: "Command Center", icon: "terminal" },
  { key: "configuration", label: "Configuration", icon: "sliders" },
  { key: "logs", label: "System Logs", icon: "file" },
];

function Icon({ name, size = 18 }: { name: string; size?: number }) {
  const paths: Record<string, ReactNode> = {
    grid: (
      <>
        <rect x="3" y="3" width="7" height="7" rx="1" />
        <rect x="14" y="3" width="7" height="7" rx="1" />
        <rect x="3" y="14" width="7" height="7" rx="1" />
        <rect x="14" y="14" width="7" height="7" rx="1" />
      </>
    ),
    satellite: (
      <>
        <path d="m13 7 4-4 4 4-4 4M3 17l4-4 4 4-4 4M10 14l4-4" />
        <circle cx="12" cy="12" r="3" />
        <path d="M5 5c3-3 6-3 8-2M19 19c-3 3-6 3-8 2" />
      </>
    ),
    pulse: <path d="M3 12h4l2-7 4 14 2-7h6" />,
    alert: (
      <>
        <path d="M12 3 2.8 20h18.4L12 3Z" />
        <path d="M12 9v5M12 17h.01" />
      </>
    ),
    terminal: (
      <>
        <path d="m5 7 4 4-4 4M11 17h8" />
        <rect x="2" y="3" width="20" height="18" rx="2" />
      </>
    ),
    sliders: (
      <>
        <path d="M4 6h10M18 6h2M4 12h2M10 12h10M4 18h7M15 18h5" />
        <circle cx="16" cy="6" r="2" />
        <circle cx="8" cy="12" r="2" />
        <circle cx="13" cy="18" r="2" />
      </>
    ),
    file: (
      <>
        <path d="M6 2h9l4 4v16H6zM14 2v5h5M9 12h6M9 16h6" />
      </>
    ),
    chevron: <path d="m9 18 6-6-6-6" />,
    bell: (
      <>
        <path d="M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M10 21h4" />
      </>
    ),
    search: (
      <>
        <circle cx="11" cy="11" r="7" />
        <path d="m20 20-4-4" />
      </>
    ),
    arrow: <path d="M5 12h14M13 6l6 6-6 6" />,
    back: <path d="M19 12H5M11 18l-6-6 6-6" />,
    radio: (
      <>
        <circle cx="12" cy="12" r="2" />
        <path d="M8.5 8.5a5 5 0 0 0 0 7M15.5 8.5a5 5 0 0 1 0 7M5 5a10 10 0 0 0 0 14M19 5a10 10 0 0 1 0 14" />
      </>
    ),
    clock: (
      <>
        <circle cx="12" cy="12" r="9" />
        <path d="M12 7v5l3 2" />
      </>
    ),
    user: (
      <>
        <circle cx="12" cy="8" r="4" />
        <path d="M4 21a8 8 0 0 1 16 0" />
      </>
    ),
    close: <path d="m6 6 12 12M18 6 6 18" />,
    check: <path d="m5 12 4 4L19 6" />,
    edit: (
      <>
        <path d="m4 16-1 5 5-1L19 9l-4-4L4 16Z" />
        <path d="m13 7 4 4" />
      </>
    ),
    download: (
      <>
        <path d="M12 3v12M7 10l5 5 5-5M4 21h16" />
      </>
    ),
    menu: <path d="M4 6h16M4 12h16M4 18h16" />,
  };
  return (
    <svg
      className="icon"
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.7"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      {paths[name]}
    </svg>
  );
}

function StatusDot({ status, label }: { status: string; label?: string }) {
  return (
    <span className={`status status-${status}`}>
      <i />
      {label ?? status}
    </span>
  );
}

function Panel({
  children,
  className = "",
  title,
  action,
}: {
  children: ReactNode;
  className?: string;
  title?: string;
  action?: ReactNode;
}) {
  return (
    <section className={`panel ${className}`}>
      {title && (
        <div className="panel-head">
          <div>
            <h2>{title}</h2>
          </div>
          {action}
        </div>
      )}
      {children}
    </section>
  );
}

function Sparkline({
  values,
  color = "#38bdf8",
  height = 150,
  label,
}: {
  values: number[];
  color?: string;
  height?: number;
  label?: string;
}) {
  const validValues = values.filter(Number.isFinite);
  const min = validValues.length ? Math.min(...validValues) : 0;
  const max = validValues.length ? Math.max(...validValues) : 1;
  const range = max - min || 1;
  const points = validValues
    .map((v, i) => `${validValues.length === 1 ? 50 : (i / (validValues.length - 1)) * 100},${90 - ((v - min) / range) * 62}`)
    .join(" ");
  const area = points ? `0,96 ${points} 100,96` : "";
  const lastPoint = points.split(" ").at(-1)?.split(",") ?? [];
  return (
    <div className="chart" style={{ height }}>
      <svg viewBox="0 0 100 100" preserveAspectRatio="none" role="img" aria-label={label}>
        <defs>
          <linearGradient id={`fill-${color.replace("#", "")}`} x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stopColor={color} stopOpacity=".2" />
            <stop offset="100%" stopColor={color} stopOpacity="0" />
          </linearGradient>
        </defs>
        {[20, 45, 70, 95].map((y) => (
          <line key={y} x1="0" y1={y} x2="100" y2={y} className="grid-line" />
        ))}
        {points && <polygon points={area} fill={`url(#fill-${color.replace("#", "")})`} />}
        {points && <polyline points={points} fill="none" stroke={color} strokeWidth="1.6" vectorEffect="non-scaling-stroke" />}
        {lastPoint.length === 2 && <circle cx={Number(lastPoint[0])} cy={Number(lastPoint[1])} r="2.3" fill={color} vectorEffect="non-scaling-stroke" />}
      </svg>
      <div className="chart-axis">
        {validValues.length ? <><span>Oldest sample</span><span>Latest sample</span></> : <span>Waiting for telemetry</span>}
      </div>
    </div>
  );
}

function Metric({
  label,
  value,
  trend,
  tone = "blue",
}: {
  label: string;
  value: string;
  trend?: string;
  tone?: string;
}) {
  return (
    <div className="metric">
      <div className={`metric-icon tone-${tone}`}>
        <Icon
          name={
            label.includes("Alert")
              ? "alert"
              : label.includes("Offline")
                ? "radio"
                : label.includes("Update")
                  ? "clock"
                  : "satellite"
          }
        />
      </div>
      <div>
        <span>{label}</span>
        <strong>{value}</strong>
        {trend && <small>{trend}</small>}
      </div>
    </div>
  );
}

function SatelliteCard({ sat, onOpen }: { sat: Satellite; onOpen: () => void }) {
  const tone = sat.status === "online" ? "good" : sat.status === "warning" ? "warn" : "bad";
  return (
    <button className={`sat-card sat-${tone}`} onClick={onOpen}>
      <div className="sat-card-top">
        <div>
          <div className="sat-orbit">
            <Icon name="satellite" size={20} />
          </div>
          <div>
            <h3>{sat.id}</h3>
            <span>{sat.orbit}</span>
          </div>
        </div>
        <StatusDot status={sat.status} label={sat.status === "warning" ? "Degraded" : sat.status} />
      </div>
      <div className="battery-line">
        <span>Battery</span>
      <strong>{displayNumber(sat.battery, 0)}{sat.battery == null ? "" : "%"}</strong>
      </div>
      <div className="progress">
        <i style={{ width: `${sat.battery ?? 0}%` }} />
      </div>
      <div className="sat-stats">
        <div>
          <span>Temperature</span>
          <b>{displayNumber(sat.temp)}{sat.temp == null ? "" : " °C"}</b>
        </div>
        <div>
          <span>Altitude</span>
          <b>{displayNumber(sat.altitude)}{sat.altitude == null ? "" : " km"}</b>
        </div>
        <div>
          <span>Velocity</span>
          <b>{displayNumber(sat.velocity, 2)}{sat.velocity == null ? "" : " km/s"}</b>
        </div>
        <div>
          <span>Signal</span>
          <b>{displayNumber(sat.signal, 0)}{sat.signal == null ? "" : "%"}</b>
        </div>
      </div>
      <div className="sat-footer">
        <span>
          <Icon name="clock" size={14} /> {sat.heartbeat}
        </span>
        <em>
          View details <Icon name="arrow" size={14} />
        </em>
      </div>
    </button>
  );
}

function Overview({
  openSatellite,
  goCommands,
  goSatellites,
  satellites,
  alerts,
  dashboard,
  refreshKey,
  apiConnected,
  streamConnected,
}: {
  openSatellite: (s: Satellite) => void;
  goCommands: () => void;
  goSatellites: () => void;
  satellites: Satellite[];
  alerts: UiAlert[];
  dashboard: Dashboard | null;
  refreshKey: number;
  apiConnected: boolean;
  streamConnected: boolean;
}) {
  const [range, setRange] = useState("5m");
  const [alertFilter, setAlertFilter] = useState("all");
  const filteredAlerts = alerts.filter((a) => alertFilter === "all" || a.level === alertFilter);
  const chartSatellite = satellites.find((satellite) => satellite.status !== "offline") ?? satellites[0];
  const { samples } = useTelemetryHistory(chartSatellite?.id ?? "", refreshKey);
  const rangeMs: Record<string, number> = { "1m": 60_000, "5m": 300_000, "15m": 900_000, "1h": 3_600_000 };
  const chartSamples = selectTelemetrySamples(samples, chartSatellite?.id ?? "", rangeMs[range]);
  const onlineCount = dashboard?.counts.online ?? 0;
  const registeredCount = dashboard?.counts.registered ?? satellites.length;
  const offlineCount = dashboard?.counts.offline ?? satellites.filter((satellite) => satellite.status === "offline").length;
  const lastTelemetry = dashboard?.lastTelemetryAt ? relativeTime(dashboard.lastTelemetryAt) : "No telemetry received";
  const average = (select: (sample: TelemetrySample) => number) => {
    const values = chartSamples.map(select).filter(Number.isFinite);
    return values.length ? values.reduce((sum, value) => sum + value, 0) / values.length : null;
  };
  const charts: Array<[string, string, number[], string]> = [
    ["Temperature", chartSatellite?.temp == null ? "—" : `${displayNumber(chartSatellite.temp)} °C`, telemetryValues(chartSamples, "temperature"), "#f59e0b"],
    ["Battery level", chartSatellite?.battery == null ? "—" : `${displayNumber(chartSatellite.battery, 0)}%`, telemetryValues(chartSamples, "battery"), "#22c55e"],
    ["Orbital altitude", chartSatellite?.altitude == null ? "—" : `${displayNumber(chartSatellite.altitude)} km`, telemetryValues(chartSamples, "altitude"), "#38bdf8"],
    ["Signal strength", chartSatellite?.signal == null ? "—" : `${displayNumber(chartSatellite.signal, 0)}%`, telemetryValues(chartSamples, "signalStrength"), "#8b5cf6"],
  ];
  const batteryAverage = average((sample) => sample.battery);
  const signalAverage = average((sample) => sample.signalStrength);
  const healthRows: Array<[string, number, string]> = [
    ["Battery capacity", Math.round(batteryAverage ?? 0), batteryAverage == null ? "No readings" : "Average reading"],
    ["Signal integrity", Math.round(signalAverage ?? 0), signalAverage == null ? "No readings" : "Average reading"],
    ["Communication links", registeredCount ? Math.round((onlineCount / registeredCount) * 100) : 0, `${onlineCount} of ${registeredCount} online`],
  ];
  return (
    <>
      <div className="mission-strip">
        <div className="mission-title">
          <div className="pulse-ring">
            <i />
          </div>
          <div>
            <span>GROUND STATION STATUS</span>
            <strong>{apiConnected ? "API CONNECTED" : "API UNAVAILABLE"}</strong>
          </div>
        </div>
        <div className="station-meta">
          <div>
            <span>STATION</span>
            <b>{dashboard?.station.stationId ?? "Ground Station"}</b>
          </div>
          <div>
            <span>NETWORK PORTS</span>
            <b>{dashboard ? `TCP ${dashboard.station.tcpPort} · UDP ${dashboard.station.udpPort}` : "—"}</b>
          </div>
          <div>
            <span>LAST TELEMETRY</span>
            <b>{lastTelemetry}</b>
          </div>
        </div>
      </div>
      <div className="metrics-grid">
        <Metric label="Registered Satellites" value={String(registeredCount).padStart(2, "0")} trend="TCP registrations" />
        <Metric label="Online Satellites" value={String(onlineCount).padStart(2, "0")} trend="Connected with recent telemetry" tone="green" />
        <Metric label="Offline Satellites" value={String(offlineCount).padStart(2, "0")} trend="No current telemetry link" tone="red" />
        <Metric label="Active Alerts" value={String(alerts.filter((alert) => alert.status.toLowerCase() === "open").length).padStart(2, "0")} trend="Read-only alert feed" tone="amber" />
        <Metric label="Last Update" value={dashboard?.lastTelemetryAt ? new Date(dashboard.lastTelemetryAt).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }) : "—"} trend="UTC · latest telemetry" tone="cyan" />
      </div>
      <div className="section-heading">
        <div>
          <p>FLEET STATUS</p>
          <h2>Satellite overview</h2>
        </div>
        <button className="text-btn" onClick={goSatellites}>
          View all satellites <Icon name="arrow" size={15} />
        </button>
      </div>
      <div className="sat-grid">
        {satellites.map((s) => (
          <SatelliteCard key={s.id} sat={s} onOpen={() => openSatellite(s)} />
        ))}
        {!satellites.length && <div className="empty-state">No satellite has registered over TCP yet.</div>}
      </div>
      <div className="section-heading">
        <div>
          <p>REAL-TIME DATA</p>
          <h2>Telemetry feed</h2>
        </div>
        <div className="segmented">
          {["1m", "5m", "15m", "1h"].map((r) => (
            <button key={r} onClick={() => setRange(r)} className={range === r ? "active" : ""}>
              {r}
            </button>
          ))}
        </div>
      </div>
      <div className="chart-grid">
        {[
          ...charts,
        ].map(([name, val, data, color]) => (
          <Panel key={name as string} className="chart-panel">
            <div className="chart-title">
              <div>
                <span>{name as string} · {chartSatellite?.id ?? "No satellite"}</span>
                <strong>{val as string}</strong>
              </div>
              <small>
                {telemetryFreshnessLabel(streamConnected, chartSatellite?.temp != null, chartSatellite?.telemetryFresh ?? false)} <i />
              </small>
            </div>
            <Sparkline
              values={data as number[]}
              color={color as string}
              label={`${name} over time`}
            />
          </Panel>
        ))}
      </div>
      <div className="split-grid">
        <Panel title="Fleet health" action={<span className="updated">Current API state</span>}>
          <div className="health-list">
            {[
              healthRows[0],
              healthRows[1],
              healthRows[2],
            ].map(([label, value, desc], i) => (
              <div className="health-row" key={label as string}>
                <div>
                  <span>{label as string}</span>
                  <b>{desc as string}</b>
                </div>
                <div className={`progress health p${i}`}>
                  <i style={{ width: `${value}%` }} />
                </div>
                <strong>{value}%</strong>
              </div>
            ))}
          </div>
        </Panel>
        <Panel
          title="Alerts & events"
          action={
            <div className="mini-tabs">
              {["all", "critical", "warning", "info"].map((f) => (
                <button
                  className={alertFilter === f ? "active" : ""}
                  onClick={() => setAlertFilter(f)}
                  key={f}
                >
                  {f}
                </button>
              ))}
            </div>
          }
        >
          <div className="alert-list">
            {filteredAlerts.slice(0, 4).map((a) => (
              <div className="alert-row" key={a.id}>
                <i className={`severity ${a.level}`}>
                  <Icon name={a.level === "info" ? "radio" : "alert"} size={15} />
                </i>
                <div>
                  <strong>{a.title}</strong>
                  <span>
                    {a.sat} · {a.time} UTC
                  </span>
                </div>
                <Icon name="chevron" size={15} />
              </div>
            ))}
          </div>
        </Panel>
      </div>
      <Panel className="command-cta">
        <div className="command-cta-icon">
          <Icon name="terminal" size={24} />
        </div>
        <div>
          <p>COMMAND CENTER</p>
          <h3>Ready to transmit</h3>
          <span>{onlineCount} connected satellite client{onlineCount === 1 ? "" : "s"}.</span>
        </div>
        <div className="command-signal">
          <span>
            <i />
            TCP COMMAND LINK
          </span>
          <b>ACK tracked by command ID</b>
        </div>
        <button className="primary-btn" onClick={goCommands}>
          Open command center <Icon name="arrow" size={16} />
        </button>
      </Panel>
    </>
  );
}

function SatellitesPage({ openSatellite, satellites }: { openSatellite: (s: Satellite) => void; satellites: Satellite[] }) {
  const [search, setSearch] = useState("");
  const [filter, setFilter] = useState("all");
  const rows = satellites.filter(
    (s) =>
      (filter === "all" || s.status === filter) &&
      s.id.toLowerCase().includes(search.toLowerCase()),
  );
  return (
    <>
      <PageIntro
        eyebrow="FLEET MANAGEMENT"
        title="Registered satellites"
        description="Only TCP clients that have completed registration appear in this list. Select and connect a satellite from its assigned browser dashboard. Connection and telemetry freshness are tracked separately."
        action={<div className="top-actions"><span className="live-badge"><i />TCP registration</span></div>}
      />
      <Panel>
        <div className="table-tools">
          <label className="search">
            <Icon name="search" />
            <input
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              placeholder="Search satellite ID..."
            />
          </label>
          <div className="segmented">
            {["all", "online", "warning", "offline"].map((f) => (
              <button key={f} className={filter === f ? "active" : ""} onClick={() => setFilter(f)}>
                {f}
              </button>
            ))}
          </div>
          <button className="secondary-btn" onClick={() => exportCsv("satellites.csv", ["Satellite ID", "Status", "Temperature", "Battery", "Altitude", "Signal", "Last heartbeat"], rows.map((satellite) => [satellite.id, satellite.status, satellite.temp, satellite.battery, satellite.altitude, satellite.signal, satellite.heartbeat]))}>
            <Icon name="download" size={16} /> Export
          </button>
        </div>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Satellite ID</th>
                <th>Status</th>
                <th>Temperature</th>
                <th>Battery</th>
                <th>Altitude</th>
                <th>Signal</th>
                <th>Last heartbeat</th>
                <th></th>
              </tr>
            </thead>
            <tbody>
              {rows.map((s) => (
                <tr key={s.id}>
                  <td>
                    <button className="sat-id" onClick={() => openSatellite(s)}>
                      <span>
                        <Icon name="satellite" size={17} />
                      </span>
                      <div>
                        <b>{s.id}</b>
                        <small>{s.orbit}</small>
                      </div>
                    </button>
                  </td>
                  <td>
                    <StatusDot status={s.status} />
                  </td>
                  <td>{displayNumber(s.temp)}{s.temp == null ? "" : " °C"}</td>
                  <td>
                    <div className="table-progress">
                      <div className="progress">
                        <i style={{ width: `${s.battery ?? 0}%` }} />
                      </div>
                      {displayNumber(s.battery, 0)}{s.battery == null ? "" : "%"}
                    </div>
                  </td>
                  <td>{displayNumber(s.altitude)}{s.altitude == null ? "" : " km"}</td>
                  <td>{displayNumber(s.signal, 0)}{s.signal == null ? "" : "%"}</td>
                  <td>{s.heartbeat}</td>
                  <td>
                    <button className="icon-btn" onClick={() => openSatellite(s)}>
                      <Icon name="chevron" />
                    </button>
                  </td>
                </tr>
              ))}
              {!rows.length && <tr><td colSpan={8} className="empty-cell">No satellites match this filter.</td></tr>}
            </tbody>
          </table>
        </div>
      </Panel>
    </>
  );
}

function TelemetryPage({ satellites, refreshKey, streamConnected }: { satellites: Satellite[]; refreshKey: number; streamConnected: boolean }) {
  const [sat, setSat] = useState(satellites[0]?.id ?? "");
  const [parameter, setParameter] = useState("Temperature");
  const [timeRange, setTimeRange] = useState("Last 15 minutes");
  useEffect(() => {
    if (!satellites.some((satellite) => satellite.id === sat)) setSat(satellites[0]?.id ?? "");
  }, [satellites, sat]);
  const { samples, error } = useTelemetryHistory(sat, refreshKey);
  const selectedSatellite = satellites.find((satellite) => satellite.id === sat);
  const rangeMs = timeRange === "Last hour" ? 3_600_000 : timeRange === "Last 24 hours" ? 86_400_000 : 900_000;
  const filteredSamples = selectTelemetrySamples(samples, sat, rangeMs);
  const selectValue = (sample: TelemetrySample) => parameter === "Temperature" ? sample.temperature
    : parameter === "Battery" ? sample.battery
      : parameter === "Altitude" ? sample.altitude : sample.signalStrength;
  const values = filteredSamples.map(selectValue);
  const latest = filteredSamples.at(-1);
  const average = values.length ? values.reduce((sum, value) => sum + value, 0) / values.length : null;
  const peak = values.length ? Math.max(...values) : null;
  const unit = parameter === "Temperature" ? " °C" : parameter === "Altitude" ? " km" : "%";
  const digits = parameter === "Battery" || parameter === "Signal strength" ? 0 : 1;
  const tableRows = [...filteredSamples].reverse().slice(0, 20).flatMap((sample) => [
    [new Date(sample.timestamp).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }), sat, "Temperature", `${displayNumber(sample.temperature)} °C`, "Valid"],
    [new Date(sample.timestamp).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }), sat, "Battery", `${displayNumber(sample.battery, 0)}%`, "Valid"],
    [new Date(sample.timestamp).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }), sat, "Altitude", `${displayNumber(sample.altitude)} km`, "Valid"],
    [new Date(sample.timestamp).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }), sat, "Velocity", `${displayNumber(sample.velocity, 2)} km/s`, "Valid"],
    [new Date(sample.timestamp).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }), sat, "Signal strength", `${displayNumber(sample.signalStrength, 0)}%`, "Valid"],
  ]);
  return (
    <>
      <PageIntro
        eyebrow="DATA ACQUISITION"
        title="Telemetry monitor"
        description="Inspect real-time and historical payload telemetry across the fleet."
        action={
          <button className="secondary-btn" onClick={() => exportCsv("telemetry.csv", ["Timestamp", "Satellite", "Temperature", "Battery", "Altitude", "Velocity", "Signal strength"], filteredSamples.map((sample) => [sample.timestamp, sample.satelliteId, sample.temperature, sample.battery, sample.altitude, sample.velocity, sample.signalStrength]))}>
            <Icon name="download" size={16} /> Export data
          </button>
        }
      />
      <div className="filter-bar">
        <Select
          label="Satellite"
          value={sat}
          onChange={setSat}
          options={satellites.map((s) => s.id)}
        />
        <Select
          label="Parameter"
          value={parameter}
          onChange={setParameter}
          options={["Temperature", "Battery", "Altitude", "Signal strength"]}
        />
        <Select
          label="Time range"
          value={timeRange}
          onChange={setTimeRange}
          options={["Last 15 minutes", "Last hour", "Last 24 hours"]}
        />
        <div className="live-badge">
          <i /> {telemetryFreshnessLabel(streamConnected, selectedSatellite?.temp != null, selectedSatellite?.telemetryFresh ?? false)}
        </div>
      </div>
      <Panel className="large-chart">
        <div className="chart-title">
          <div>
            <span>
              {parameter.toUpperCase()} · {sat}
            </span>
            <strong>{latest ? `${displayNumber(selectValue(latest), digits)}${unit}` : "—"}</strong>
          </div>
          <div className="chart-legend">
            <span>
              <i /> Sensor A
            </span>
            <span>
              <i /> Sensor B
            </span>
          </div>
        </div>
        <Sparkline
          values={values}
          color="#38bdf8"
          height={320}
          label="Detailed telemetry data"
        />
      </Panel>
      <div className="metrics-grid four">
        <Metric label="Latest reading" value={latest ? `${displayNumber(selectValue(latest), digits)}${unit}` : "—"} trend={latest ? relativeTime(latest.timestamp) : "No sample"} />
        <Metric label="Average" value={average == null ? "—" : `${displayNumber(average, digits)}${unit}`} trend="Selected period" tone="green" />
        <Metric label="Peak value" value={peak == null ? "—" : `${displayNumber(peak, digits)}${unit}`} trend={latest ? new Date(latest.timestamp).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }) : "No sample"} tone="amber" />
        <Metric label="Samples" value={String(filteredSamples.length)} trend="Selected period" tone="cyan" />
      </div>
      {error && <div className="error-banner">{error}</div>}
      <Panel
        title="Telemetry events"
        action={<span className="updated">Telemetry history · {sat || "no satellite selected"}</span>}
      >
      <DataTable type="telemetry" rows={tableRows} />
      </Panel>
    </>
  );
}

function AlertsPage({ alerts, events, satellites, onUpdated }: {
  alerts: UiAlert[];
  events: UiAlert[];
  satellites: Satellite[];
  onUpdated: () => void;
}) {
  const [filter, setFilter] = useState("all");
  const [search, setSearch] = useState("");
  const [selectedSatellite, setSelectedSatellite] = useState("All satellites");
  const [confirmClear, setConfirmClear] = useState(false);
  const [clearing, setClearing] = useState(false);
  const [clearFeedback, setClearFeedback] = useState<{ kind: "success" | "error"; message: string } | null>(null);
  const clearingRequest = useRef(false);
  const allRows = [...alerts];
  const includedIds = new Set(allRows.map((row) => row.id));
  events.forEach((event) => {
    if (!includedIds.has(event.id)) {
      includedIds.add(event.id);
      allRows.push(event);
    }
  });
  const rows = allRows.filter((a) => (filter === "all" || a.level === filter)
    && (selectedSatellite === "All satellites" || a.sat === selectedSatellite)
    && `${a.title} ${a.detail} ${a.sat}`.toLowerCase().includes(search.toLowerCase()))
    .sort((a, b) => b.createdAt.localeCompare(a.createdAt));
  const count = (level: string) => alerts.filter((alert) => alert.level === level).length;
  const clearAlerts = async () => {
    if (clearingRequest.current) return;
    clearingRequest.current = true;
    setClearing(true);
    setClearFeedback(null);
    try {
      await api.clearAlerts();
      setConfirmClear(false);
      setClearFeedback({ kind: "success", message: "Alert feed cleared. Historical events and telemetry remain available." });
      onUpdated();
    } catch (reason) {
      setClearFeedback({ kind: "error", message: reason instanceof Error ? reason.message : "Could not clear alerts." });
    } finally {
      clearingRequest.current = false;
      setClearing(false);
    }
  };
  return (
    <>
      <PageIntro
        eyebrow="EVENT MANAGEMENT"
        title="Alerts & events"
        description="Review the alert feed and recorded station events. Clearing alerts leaves historical events and telemetry intact."
      />
      <div className="alert-summary">
        <div>
          <span className="critical">{count("critical")}</span>
          <p>Critical</p>
          <small>Requires action</small>
        </div>
        <div>
          <span className="warning">{count("warning")}</span>
          <p>Warning</p>
          <small>Under observation</small>
        </div>
        <div>
          <span className="info">{count("info")}</span>
          <p>Information</p>
          <small>Last 24 hours</small>
        </div>
        <div>
          <span className="resolved">{alerts.filter((alert) => alert.status.toLowerCase() === "resolved").length}</span>
          <p>Resolved</p>
          <small>Last 24 hours</small>
        </div>
      </div>
      {clearFeedback?.kind === "success" && <div className="success-banner" role="status">{clearFeedback.message}</div>}
      {clearFeedback?.kind === "error" && <div className="error-banner" role="alert">{clearFeedback.message}</div>}
      <Panel>
        <div className="table-tools">
          <label className="search">
            <Icon name="search" />
            <input value={search} onChange={(event) => setSearch(event.target.value)} placeholder="Search event details..." />
          </label>
          <div className="segmented">
            {["all", "critical", "warning", "info"].map((f) => (
              <button key={f} className={filter === f ? "active" : ""} onClick={() => setFilter(f)}>
                {f}
              </button>
            ))}
          </div>
          <Select
            value={selectedSatellite}
            onChange={setSelectedSatellite}
            options={["All satellites", ...satellites.map((s) => s.id)]}
          />
          <button className="secondary-btn" type="button" onClick={() => { setClearFeedback(null); setConfirmClear(true); }} disabled={clearing}>
            {clearing ? "Clearing..." : "Clear Alerts"}
          </button>
        </div>
        <div className="event-list">
          {rows.map((a) => (
            <div className="event-row" key={a.id}>
              <i className={`severity ${a.level}`}>
                <Icon name={a.level === "info" ? "radio" : "alert"} />
              </i>
              <div className="event-main">
                <div>
                  <span className={`tag ${a.level}`}>{a.level}</span>
                  <strong>{a.title}</strong>
                </div>
                <p>{a.detail}</p>
              </div>
              <div className="event-sat">
                <b>{a.sat}</b>
                <span>{a.time} UTC</span>
              </div>
              <span className={`event-status ${a.status.toLowerCase()}`}>{a.status}</span>
              <span className="icon-btn" aria-hidden="true">
                <Icon name="chevron" />
              </span>
            </div>
          ))}
          {!rows.length && <div className="empty-state">No alerts match the selected filters.</div>}
        </div>
      </Panel>
      {confirmClear && (
        <Modal title="Clear alert feed?" onClose={() => { if (!clearing) setConfirmClear(false); }}>
          <p>This removes alerts from the alert feed and its counts. Historical events and telemetry history will be preserved.</p>
          <div className="modal-actions">
            <button className="secondary-btn" type="button" onClick={() => setConfirmClear(false)} disabled={clearing}>Cancel</button>
            <button className="primary-btn" type="button" onClick={() => void clearAlerts()} disabled={clearing}>
              {clearing ? "Clearing..." : "Clear Alerts"}
            </button>
          </div>
        </Modal>
      )}
    </>
  );
}

function CommandCenter({ satellites, commands, onUpdated }: { satellites: Satellite[]; commands: CommandRecord[]; onUpdated: () => void }) {
  const [sat, setSat] = useState(satellites[0]?.id ?? "");
  const [command, setCommand] = useState("STATUS");
  const [confirm, setConfirm] = useState(false);
  const [sending, setSending] = useState(false);
  const [result, setResult] = useState<CommandRecord | null>(null);
  const [error, setError] = useState("");
  useEffect(() => {
    if (!satellites.some((satellite) => satellite.id === sat)) setSat(satellites[0]?.id ?? "");
  }, [satellites, sat]);
  useEffect(() => {
    if (!result) return;
    const latest = commands.find((record) => record.commandId === result.commandId);
    if (latest) {
      const latestVersion = latestCommandVersion(result, latest);
      if (latestVersion !== result) setResult(latestVersion);
    }
  }, [commands, result]);
  const selectedSatellite = satellites.find((satellite) => satellite.id === sat);
  const connected = Boolean(selectedSatellite?.connected);
  const execute = async () => {
    setConfirm(false);
    setSending(true);
    setError("");
    setResult(null);
    try {
      let current = (await api.submitCommand(sat, command)).command;
      setResult(current);
      const deadline = Date.now() + 6500;
      while (current.status === "PENDING" && Date.now() < deadline) {
        await new Promise((resolve) => window.setTimeout(resolve, 250));
        current = (await api.command(current.commandId)).command;
        setResult(current);
      }
      onUpdated();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Command submission failed");
    } finally {
      setSending(false);
    }
  };
  const send = () =>
    ["RESTART", "PAUSE", "RESUME"].includes(command) ? setConfirm(true) : void execute();
  return (
    <>
      <PageIntro
        eyebrow="REMOTE COMMANDS"
        title="Command center"
        description="Send TCP commands to registered clients and track each correlated acknowledgement."
      />
      <div className="command-layout">
        <Panel className="command-console" title="New command">
          <div className="secure-line">
            <span>
              <i /> {tcpSessionLabel(selectedSatellite?.connected, selectedSatellite?.operatingStatus, selectedSatellite?.recovering)}
            </span>
            <b>Newline-delimited JSON</b>
          </div>
          {selectedSatellite && <div className="remote-note"><Icon name="pulse" /><p><strong>{selectedSatellite.telemetryPaused ? "Telemetry paused" : `${selectedSatellite.configuration.telemetryMode} mode active`}</strong><span>{selectedSatellite.telemetryPaused ? "No telemetry is transmitted while paused. Resume returns to the selected Manual or Simulation mode; heartbeat liveness continues." : selectedSatellite.configuration.telemetryMode === "MANUAL" ? "Manual mode sends only submitted readings." : "Simulation mode sends periodic generated readings."}</span></p></div>}
          <Select
            label="Target satellite"
            value={sat}
            onChange={setSat}
            options={satellites.map((satellite) => satellite.id)}
          />
          <label className="field-label">Command</label>
          <div className="command-options">
            {["STATUS", "PAUSE", "RESUME", "RESTART"].map((c) => (
              <button
                key={c}
                onClick={() => setCommand(c)}
                className={command === c ? "active" : ""}
              >
                <Icon name={c === "STATUS" ? "pulse" : "terminal"} />
                <b>{c}</b>
                <span>
                  {c === "STATUS"
                    ? "Request system report"
                    : c === "PAUSE"
                      ? "Suspend operations"
                      : c === "RESUME"
                        ? "Resume operations"
                        : "Reset satellite simulation"}
                </span>
              </button>
            ))}
          </div>
          <div className="command-preview">
            <span>TRANSMISSION PREVIEW</span>
            <code>
              {sat || "No target"} :: COMMAND/{command} · ID assigned on submit
            </code>
          </div>
          <button className="primary-btn full" onClick={send} disabled={!connected || sending || !sat}>
            {sending ? "Waiting for satellite ACK..." : "Send command"}
            <Icon name="arrow" />
          </button>
        </Panel>
        <div className="command-side">
          <Panel title="Execution status">
            <div className={`execution ${result?.status.toLowerCase() ?? "idle"}`}>
              <div>
                <Icon name={result?.status === "ACKNOWLEDGED" ? "check" : result ? "alert" : "radio"} size={28} />
              </div>
              <strong>
                {sending ? "Awaiting satellite response" : result?.status ?? "Awaiting command"}
              </strong>
              <span>
                {result?.error ?? (result?.ackStatus ? `Satellite returned ${result.ackStatus}.` : error || (connected ? "Select a command to begin." : "Select a connected satellite."))}
              </span>
            </div>
            {result && <small className="command-id">Command ID: {result.commandId}</small>}
          </Panel>
          <Panel title="Command history">
            <div className="history">
              {commands.slice(0, 20).map((record) => (
                <div key={record.commandId}>
                  <i className={record.status.toLowerCase()} />
                  <div>
                    <b>{record.command}</b>
                    <span>
                      {record.satelliteId} · {new Date(record.requestedAt).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" })}
                    </span>
                  </div>
                  <em>{record.status}</em>
                </div>
              ))}
              {!commands.length && <div className="empty-state">No commands have been submitted.</div>}
            </div>
          </Panel>
        </div>
      </div>
      {confirm && (
        <Modal title={`Confirm ${command} command`} onClose={() => setConfirm(false)}>
          <p>
            This command will be sent to <strong>{sat}</strong>. Its result will be shown only after the satellite responds.
          </p>
          <div className="modal-actions">
            <button className="secondary-btn" onClick={() => setConfirm(false)}>
              Cancel
            </button>
            <button className="danger-btn" onClick={execute}>
              Confirm & transmit
            </button>
          </div>
        </Modal>
      )}
    </>
  );
}

function ConfigurationPage({ configuration, onUpdated }: { configuration: StationConfiguration | null; onUpdated: () => void }) {
  const [edit, setEdit] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const [saved, setSaved] = useState(false);
  const [error, setError] = useState("");
  const [draft, setDraft] = useState<StationConfiguration>({
    stationId: "GS-EU-01", location: "Darmstadt, DE", tcpPort: 6000, udpPort: 5001,
    offlineTimeoutMs: 5000, defaultTelemetryIntervalMs: 1000, defaultHeartbeatIntervalMs: 2000,
  });
  useEffect(() => { if (configuration && !edit) setDraft(configuration); }, [configuration, edit]);
  const save = async () => {
    setError("");
    try {
      await api.updateStationConfiguration(draft);
      setSaved(true);
      setEdit(false);
      setConfirm(false);
      onUpdated();
    } catch (reason) {
      setConfirm(false);
      setError(reason instanceof Error ? reason.message : "Configuration update failed");
    }
  };
  return (
    <>
      <PageIntro
        eyebrow="GROUND STATION"
        title="System configuration"
        description="Manage the Ground Station identity, offline timeout and client defaults."
        action={
          <button className="secondary-btn" onClick={() => setEdit(!edit)}>
            <Icon name="edit" size={16} />
            {edit ? "Cancel editing" : "Edit configuration"}
          </button>
        }
      />
      {saved && (
        <div className="success-banner">
          <Icon name="check" /> Station configuration updated.
        </div>
      )}
      {error && <div className="error-banner">{error}</div>}
      <div className="config-grid">
        <Panel title="Network & communication">
          <div className="settings-list">
            <ConfigField label="TCP server port" value={String(draft.tcpPort)} edit={false} />
            <ConfigField label="UDP receiver port" value={String(draft.udpPort)} edit={false} />
          </div>
          <div className="config-note">
            <Icon name="alert" />
            <span>
              Ports remain fixed for this running process. Defaults are TCP 6000 and UDP 5001; port changes require restart.
            </span>
          </div>
        </Panel>
        <Panel title="Telemetry defaults">
          <div className="settings-list">
            <ConfigField label="Default telemetry interval" value={String(draft.defaultTelemetryIntervalMs)} unit="ms" edit={edit} type="number" min={100} max={60000} onChange={(value) => setDraft({ ...draft, defaultTelemetryIntervalMs: Number(value) })} />
            <ConfigField label="Default heartbeat interval" value={String(draft.defaultHeartbeatIntervalMs)} unit="ms" edit={edit} type="number" min={250} max={60000} onChange={(value) => setDraft({ ...draft, defaultHeartbeatIntervalMs: Number(value) })} />
            <ConfigField label="Offline detection timeout" value={String(draft.offlineTimeoutMs)} unit="ms" edit={edit} type="number" min={1000} max={300000} onChange={(value) => setDraft({ ...draft, offlineTimeoutMs: Number(value) })} />
          </div>
          <div className="config-note"><Icon name="radio" /><span>Station defaults apply to new satellite registrations. Existing clients are updated individually, and changes take effect after a correlated ACK.</span></div>
        </Panel>
        <Panel title="Station identity">
          <div className="settings-list">
            <ConfigField label="Station identifier" value={draft.stationId} edit={edit} onChange={(value) => setDraft({ ...draft, stationId: value })} />
            <ConfigField label="Location" value={draft.location} edit={edit} onChange={(value) => setDraft({ ...draft, location: value })} />
            <ConfigField label="REST API" value="/api/v1" edit={false} />
          </div>
        </Panel>
        <Panel title="API integration">
          <div className="settings-list">
            <ConfigField label="Live updates" value="Server-Sent Events" edit={false} />
            <ConfigField label="Satellite transport" value="TCP commands · UDP telemetry" edit={false} />
            <ConfigField label="Authentication" value="Not configured" edit={false} />
          </div>
        </Panel>
      </div>
      {edit && (
        <div className="sticky-actions">
          <span>Unsaved configuration changes</span>
          <div>
            <button className="secondary-btn" onClick={() => setEdit(false)}>
              Discard
            </button>
            <button className="primary-btn" onClick={() => setConfirm(true)}>
              Apply settings
            </button>
          </div>
        </div>
      )}
      {confirm && (
        <Modal title="Save station configuration?" onClose={() => setConfirm(false)}>
          <p>
            Station identity and offline detection settings take effect in the API. Current network ports remain active until the server restarts.
          </p>
          <div className="modal-actions">
            <button className="secondary-btn" onClick={() => setConfirm(false)}>
              Review changes
            </button>
            <button className="primary-btn" onClick={() => void save()}>
              Save settings
            </button>
          </div>
        </Modal>
      )}
    </>
  );
}

function LogsPage({ events }: { events: EventRecord[] }) {
  const [search, setSearch] = useState("");
  const [service, setService] = useState("All services");
  const [level, setLevel] = useState("All levels");
  const rows = events.map((event) => {
    const type = event.type.toUpperCase();
    const serviceName = type.includes("TELEMETRY") ? "Telemetry"
      : type.includes("COMMAND") || type.includes("ACK") ? "Command relay"
        : type.includes("CONFIG") ? "Configuration" : "Network";
    const severity = event.severity?.toUpperCase() ?? (type.includes("OFFLINE") || type.includes("FAILED") ? "ERROR" : type.includes("ALERT") || type.includes("BATTERY") || type.includes("TEMPERATURE") ? "WARN" : "INFO");
    const message = typeof event.message === "string" ? event.message
      : typeof event.data === "string" ? event.data
        : event.data == null ? event.type : JSON.stringify(event.data);
    const timestamp = event.timestamp ?? event.createdAt ?? "";
    const eventId = event.eventId ?? `${timestamp}-${event.satelliteId ?? "station"}-${event.type}`;
    return [timestamp ? new Date(timestamp).toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }) : "—", severity, serviceName, `${event.satelliteId ?? "Station"}: ${message}`, eventId];
  }).filter((row) => (service === "All services" || row[2] === service)
    && (level === "All levels" || row[1] === level.toUpperCase())
    && row.join(" ").toLowerCase().includes(search.toLowerCase()));
  return (
    <>
      <PageIntro
        eyebrow="SYSTEM DIAGNOSTICS"
        title="System logs"
        description="Inspect live station events and the event history recorded by the Ground Station."
        action={
          <button className="secondary-btn" onClick={() => exportCsv("system-events.csv", ["Timestamp", "Level", "Service", "Message", "Event ID"], rows)}>
            <Icon name="download" size={16} /> Download logs
          </button>
        }
      />
      <Panel>
        <div className="table-tools">
          <label className="search">
            <Icon name="search" />
            <input value={search} onChange={(event) => setSearch(event.target.value)} placeholder="Search log entries..." />
          </label>
          <Select
            value="All services"
            onChange={setService}
            options={["All services", "Telemetry", "Command relay", "Configuration", "Network"]}
          />
          <Select value={level} onChange={setLevel} options={["All levels", "Info", "Warn", "Error"]} />
          <div className="live-badge">
            <i /> STREAMING
          </div>
        </div>
        <DataTable type="logs" rows={rows} />
      </Panel>
    </>
  );
}

function SatelliteDashboard({ satellite, onBack, refreshKey, events, commands, onUpdated }: {
  satellite: Satellite;
  onBack: () => void;
  refreshKey: number;
  events: EventRecord[];
  commands: CommandRecord[];
  onUpdated: () => void;
}) {
  const [editing, setEditing] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const [result, setResult] = useState<CommandRecord | null>(null);
  const [manualResult, setManualResult] = useState<CommandRecord | null>(null);
  const [manualError, setManualError] = useState("");
  const [applyingManual, setApplyingManual] = useState(false);
  const [editingManual, setEditingManual] = useState(false);
  const [manualDraft, setManualDraft] = useState<ManualTelemetryValues>({
    temperature: satellite.temp ?? 25,
    battery: satellite.battery ?? 80,
    altitude: satellite.altitude ?? 400,
    velocity: satellite.velocity ?? 7,
    signalStrength: satellite.signal ?? 75,
  });
  const [error, setError] = useState("");
  const [draft, setDraft] = useState<SatelliteConfiguration>(satellite.configuration);
  const { samples } = useTelemetryHistory(satellite.id, refreshKey);
  useEffect(() => { if (!editing) setDraft(satellite.configuration); }, [satellite.configuration, editing]);
  useEffect(() => {
    if (!editingManual && satellite.temp != null && satellite.battery != null && satellite.altitude != null
      && satellite.velocity != null && satellite.signal != null) {
      setManualDraft({ temperature: satellite.temp, battery: satellite.battery, altitude: satellite.altitude,
        velocity: satellite.velocity, signalStrength: satellite.signal });
    }
  }, [satellite, editingManual]);
  const setNumber = (key: keyof SatelliteConfiguration, value: string) => setDraft({ ...draft, [key]: Number(value) });
  const apply = async () => {
    setConfirm(false);
    setResult(null);
    setError("");
    try {
      let current = (await api.updateSatelliteConfiguration(satellite.id, draft)).command;
      setResult(current);
      const deadline = Date.now() + 6500;
      while (current.status === "PENDING" && Date.now() < deadline) {
        await new Promise((resolve) => window.setTimeout(resolve, 250));
        current = (await api.command(current.commandId)).command;
        setResult(current);
      }
      if (current.status === "ACKNOWLEDGED") setEditing(false);
      onUpdated();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Configuration request failed");
    }
  };
  const applyManualTelemetry = async (event: FormEvent) => {
    event.preventDefault();
    const { temperature, battery, altitude, velocity, signalStrength } = manualDraft;
    if (temperature < -100 || temperature > 150 || battery < 0 || battery > 100
      || altitude < 0 || altitude > 100000 || velocity < 0 || velocity > 100
      || signalStrength < 0 || signalStrength > 100) {
      setManualError("Temperature must be −100 to 150 °C; battery and signal 0 to 100%; altitude 0 to 100,000 km; velocity 0 to 100 km/s.");
      return;
    }
    setApplyingManual(true);
    setManualError("");
    setManualResult(null);
    try {
      let current = (await api.submitManualTelemetry(satellite.id, manualDraft)).command;
      setManualResult(current);
      const deadline = Date.now() + 6500;
      while (current.status === "PENDING" && Date.now() < deadline) {
        await new Promise((resolve) => window.setTimeout(resolve, 250));
        current = (await api.command(current.commandId)).command;
        setManualResult(current);
      }
      if (current.status === "ACKNOWLEDGED") setEditingManual(false);
      onUpdated();
    } catch (reason) {
      setManualError(reason instanceof Error ? reason.message : "Manual telemetry could not be submitted.");
    } finally {
      setApplyingManual(false);
    }
  };
  const activity = [
    ...events.filter((event) => event.satelliteId === satellite.id).map((event) => ({
      key: event.eventId ?? `${event.timestamp}-${event.type}`,
      timestamp: event.timestamp ?? event.createdAt ?? "",
      title: event.type.replace(/_/g, " "),
      detail: typeof event.data === "string" ? event.data : event.message ?? event.type,
      tone: event.type.toLowerCase().includes("offline") ? "warn" : "good",
    })),
    ...commands.filter((command) => command.satelliteId === satellite.id).map((command) => ({
      key: command.commandId,
      timestamp: command.completedAt ?? command.requestedAt,
      title: `${command.command} ${command.status}`,
      detail: command.error ?? command.ackStatus ?? command.commandId,
      tone: command.status === "ACKNOWLEDGED" ? "good" : "warn",
    })),
  ].sort((a, b) => b.timestamp.localeCompare(a.timestamp)).slice(0, 6);
  const orderedSamples = samples.filter((sample) => sample.satelliteId === satellite.id);
  const charts: Array<[string, string, number[], string]> = [
    ["Temperature", satellite.temp == null ? "—" : `${displayNumber(satellite.temp)} °C`, orderedSamples.map((sample) => sample.temperature), "#f59e0b"],
    ["Battery", satellite.battery == null ? "—" : `${displayNumber(satellite.battery, 0)}%`, orderedSamples.map((sample) => sample.battery), "#22c55e"],
    ["Signal strength", satellite.signal == null ? "—" : `${displayNumber(satellite.signal, 0)}%`, orderedSamples.map((sample) => sample.signalStrength), "#38bdf8"],
  ];
  const statusTone = result?.status.toLowerCase() ?? "idle";
  return (
    <>
      <button className="back-btn" onClick={onBack}>
        <Icon name="back" /> Back to Ground Station
      </button>
      <div className="sat-detail-head">
        <div className="sat-detail-id">
          <div>
            <Icon name="satellite" size={29} />
          </div>
          <section>
            <span>INDIVIDUAL SATELLITE</span>
            <h1>{satellite.id}</h1>
            <p>{satellite.connected ? "TCP client registered" : "TCP client disconnected"} · {satellite.telemetryPaused ? "TELEMETRY PAUSED" : `${satellite.configuration.telemetryMode} MODE`} · {satellite.recovering ? "RECOVERING · " : ""}{satellite.operatingStatus}</p>
          </section>
        </div>
        <div className="detail-connection">
          <StatusDot status={satellite.status} label={satellite.recovering ? `Recovering · ${satellite.operatingStatus}` : undefined} />
          <div>
            <span>CONNECTION</span>
            <b>{satellite.remoteAddress ?? "Unavailable"}</b>
          </div>
          <div>
            <span>LAST HEARTBEAT</span>
            <b>{relativeTime(satellite.lastHeartbeatAt)}</b>
          </div>
          <div>
            <span>TELEMETRY FRESHNESS</span>
            <b>{satellite.telemetryFresh ? "Fresh" : "Stale"}</b>
          </div>
        </div>
      </div>
      <div className="parameter-grid">
        {[
          ["Temperature", satellite.temp == null ? "—" : `${displayNumber(satellite.temp)} °C`, satellite.telemetryFresh ? "Fresh reading" : "Stale · retained"],
          ["Battery", satellite.battery == null ? "—" : `${displayNumber(satellite.battery, 0)}%`, satellite.telemetryFresh ? "Fresh reading" : "Stale · retained"],
          ["Altitude", satellite.altitude == null ? "—" : `${displayNumber(satellite.altitude)} km`, satellite.telemetryFresh ? "Fresh reading" : "Stale · retained"],
          ["Velocity", satellite.velocity == null ? "—" : `${displayNumber(satellite.velocity, 2)} km/s`, satellite.telemetryFresh ? "Fresh reading" : "Stale · retained"],
          ["Signal strength", satellite.signal == null ? "—" : `${displayNumber(satellite.signal, 0)}%`, satellite.telemetryFresh ? "Fresh reading" : "Stale · retained"],
          ["Telemetry interval", `${satellite.configuration.telemetryIntervalMs.toLocaleString()} ms`, "ACK confirmed"],
          ["Heartbeat interval", `${satellite.configuration.heartbeatIntervalMs.toLocaleString()} ms`, "ACK confirmed"],
          ["Operating mode", satellite.configuration.telemetryMode, "ACK confirmed"],
          ["Telemetry state", satellite.telemetryPaused ? "PAUSED" : "ACTIVE", satellite.telemetryPaused ? "Resume to transmit" : "Heartbeat independent"],
        ].map(([a, b, c], i) => (
          <div className="parameter" key={a}>
            <div className={`tone-${i === 0 ? "amber" : i === 1 ? "green" : "blue"}`}>
              <Icon name={i < 2 ? "pulse" : i === 4 ? "radio" : "clock"} />
            </div>
            <span>{a}</span>
            <strong>{b}</strong>
            <small>{c}</small>
          </div>
        ))}
      </div>
      {result && (
        <div className={`operation-banner ${statusTone}`}>
          <div>{result.status === "PENDING" ? <span className="spinner" /> : <Icon name={result.status === "ACKNOWLEDGED" ? "check" : "alert"} />}</div>
          <section>
            <strong>
              {result.status === "PENDING" ? "Configuration update pending acknowledgement" : `Configuration ${result.status.toLowerCase()}`}
            </strong>
            <span>
              {result.status === "PENDING" ? `Waiting for ${satellite.id} to acknowledge command ${result.commandId}.` : result.error ?? (result.status === "ACKNOWLEDGED" ? `Confirmed by ${satellite.id} with ACK ${result.ackStatus}.` : result.ackStatus ?? "Configuration was not applied.")}
            </span>
          </section>
        </div>
      )}
      {error && <div className="error-banner">{error}</div>}
      <div className="detail-main">
        <Panel
          title="Remote configuration"
          action={
            !editing ? (
              <button
                className="secondary-btn"
                onClick={() => {
                  setEditing(true);
                  setResult(null);
                  setError("");
                }}
              >
                <Icon name="edit" size={15} /> Edit parameters
              </button>
            ) : undefined
          }
        >
          <div className="remote-note">
            <Icon name="radio" />
            <p>
              <strong>Remote operation</strong>
              <span>
                Changes are transmitted through the Ground Station and only become active after
                satellite acknowledgement.
              </span>
            </p>
          </div>
          <div className="config-form">
            <label>
              <span>Telemetry mode</span>
              <div>
                <select disabled={!editing || !satellite.connected} value={draft.telemetryMode}
                  onChange={(event) => setDraft({ ...draft, telemetryMode: event.target.value as SatelliteConfiguration["telemetryMode"] })}>
                  <option value="MANUAL">Manual</option><option value="SIMULATION">Simulation</option>
                </select>
              </div>
            </label>
            {draft.telemetryMode === "SIMULATION" && [
              ["Telemetry interval", "telemetryIntervalMs", "ms", 100, 60000],
              ["Heartbeat interval", "heartbeatIntervalMs", "ms", 250, 60000],
              ["Minimum temperature", "minimumTemperature", "°C", -100, 150],
              ["Maximum temperature", "maximumTemperature", "°C", -100, 150],
              ["Simulated battery level", "simulatedBatteryLevel", "%", 0, 100],
              ["Simulated signal strength", "simulatedSignalStrength", "%", 0, 100],
            ].map(([label, key, unit, min, max]) => (
              <label key={label}>
                <span>{label}</span>
                <div>
                  <input type="number" step="any" min={Number(min)} max={Number(max)} disabled={!editing || !satellite.connected} value={draft[key as keyof SatelliteConfiguration]} onChange={(event) => setNumber(key as keyof SatelliteConfiguration, event.target.value)} />
                  <em>{unit}</em>
                </div>
              </label>
            ))}
            {draft.telemetryMode === "MANUAL" && <div className="remote-note"><Icon name="pulse" /><p><strong>Manual mode</strong><span>Automatic random telemetry is paused. Submitted values remain active until another manual update or a new simulation reading arrives.</span></p></div>}
          </div>
          <div className="confirmed">
            <span>LAST CONFIRMED CONFIGURATION</span>
            <b>{satellite.connected ? "Satellite connected" : "No active satellite connection"}</b>
            <small>Configuration is held in memory for this client session.</small>
          </div>
          {editing && (
            <div className="form-actions">
              <button className="secondary-btn" onClick={() => { setEditing(false); setDraft(satellite.configuration); }}>
                Cancel
              </button>
              <button className="primary-btn" onClick={() => setConfirm(true)} disabled={!satellite.connected}>
                Apply changes remotely
              </button>
            </div>
          )}
        </Panel>
        {satellite.configuration.telemetryMode === "MANUAL" && <Panel title="Manual telemetry values" action={<span className="live-badge"><i /> MANUAL MODE</span>}>
          <div className="remote-note"><Icon name="pulse" /><p><strong>{satellite.telemetryPaused ? "Telemetry paused" : "Current reading"}</strong><span>{satellite.telemetryPaused ? "Manual readings are held while paused. Resume this satellite before submitting a new reading." : "Each applied reading is sent to the selected satellite, received through UDP and added to dashboard history and charts."}</span></p></div>
          <form onSubmit={(event) => void applyManualTelemetry(event)}>
            <div className="config-form">
              {([
                ["Temperature", "temperature", "°C", -100, 150],
                ["Battery level", "battery", "%", 0, 100],
                ["Altitude", "altitude", "km", 0, 100000],
                ["Velocity", "velocity", "km/s", 0, 100],
                ["Signal strength", "signalStrength", "%", 0, 100],
              ] as const).map(([label, key, unit, min, max]) => <label key={key}><span>{label}</span><div><input type="number" step="any" min={min} max={max} value={manualDraft[key]} disabled={!editingManual || applyingManual || !satellite.connected} onChange={(event) => setManualDraft({ ...manualDraft, [key]: Number(event.target.value) })} /><em>{unit}</em></div></label>)}
            </div>
            {manualError && <div className="error-banner" role="alert">{manualError}</div>}
            {manualResult && <div className={`operation-banner ${manualResult.status.toLowerCase()}`} role="status"><div>{manualResult.status === "PENDING" ? <span className="spinner" /> : <Icon name={manualResult.status === "ACKNOWLEDGED" ? "check" : "alert"} />}</div><section><strong>Manual telemetry {manualResult.status.toLowerCase()}</strong><span>{manualResult.status === "PENDING" ? `Waiting for ${satellite.id} to acknowledge command ${manualResult.commandId}.` : manualResult.error ?? manualResult.ackStatus ?? "Telemetry update complete."}</span></section></div>}
            <div className="form-actions">
              {!editingManual ? <button className="secondary-btn" type="button" onClick={() => { setEditingManual(true); setManualError(""); }}>Edit values</button> : <><button className="secondary-btn" type="button" onClick={() => { setEditingManual(false); setManualError(""); }}>Cancel</button><button className="primary-btn" type="submit" disabled={applyingManual || !satellite.connected || satellite.telemetryPaused}>{applyingManual ? "Waiting for acknowledgement…" : "Save / Apply telemetry"}</button></>}
            </div>
          </form>
        </Panel>}
        <Panel title="Recent activity">
          <div className="timeline">
            {activity.map((item) => (
              <div key={item.key}>
                <i className={item.tone} />
                <section>
                  <b>{item.title}</b>
                  <span>{item.detail}</span>
                </section>
                <time>{item.timestamp ? relativeTime(item.timestamp) : "—"}</time>
              </div>
            ))}
            {!activity.length && <div className="empty-state">No recent events or commands for this satellite.</div>}
          </div>
        </Panel>
      </div>
      <div className="section-heading">
        <div>
          <p>TELEMETRY</p>
          <h2>Individual sensor trends</h2>
        </div>
        <div className="segmented">
          <button className="active">15m</button>
          <button>1h</button>
          <button>24h</button>
        </div>
      </div>
      <div className="chart-grid three">
        {[
          ...charts,
        ].map(([a, b, c, d]) => (
          <Panel className="chart-panel" key={a as string}>
            <div className="chart-title">
              <div>
                <span>{a as string}</span>
                <strong>{b as string}</strong>
              </div>
              <small>{satellite.telemetryFresh ? "FRESH DATA" : "STALE DATA"}</small>
            </div>
            <Sparkline values={c as number[]} color={d as string} height={140} />
          </Panel>
        ))}
      </div>
      {confirm && (
        <Modal title="Transmit configuration update?" onClose={() => setConfirm(false)}>
          <p>
            The new values will be sent as a remote operation to <strong>{satellite.id}</strong>.
            They will remain pending until an acknowledgement is received.
          </p>
          <div className="modal-actions">
            <button className="secondary-btn" onClick={() => setConfirm(false)}>
              Cancel
            </button>
            <button className="primary-btn" onClick={() => void apply()} disabled={!satellite.connected}>
              Transmit update
            </button>
          </div>
        </Modal>
      )}
    </>
  );
}

function PageIntro({
  eyebrow,
  title,
  description,
  action,
}: {
  eyebrow: string;
  title: string;
  description: string;
  action?: ReactNode;
}) {
  return (
    <div className="page-intro">
      <div>
        <span>{eyebrow}</span>
        <h1>{title}</h1>
        <p>{description}</p>
      </div>
      {action}
    </div>
  );
}
function Select({
  label,
  value,
  options,
  onChange,
}: {
  label?: string;
  value: string;
  options: string[];
  onChange?: (v: string) => void;
}) {
  return (
    <label className="select-field">
      {label && <span>{label}</span>}
      <select value={value} onChange={(e) => onChange?.(e.target.value)}>
        {options.map((o) => (
          <option key={o}>{o}</option>
        ))}
      </select>
    </label>
  );
}
function ConfigField({
  label,
  value,
  edit,
  onChange,
  type = "text",
  unit,
  min,
  max,
}: {
  label: string;
  value: string;
  edit: boolean;
  onChange?: (value: string) => void;
  type?: "text" | "number";
  unit?: string;
  min?: number;
  max?: number;
}) {
  return (
    <label className="config-field">
      <span>{label}</span>
      {edit ? <div><input type={type} value={value} min={min} max={max} onChange={(event) => onChange?.(event.target.value)} /><em>{unit}</em></div> : <b>{value}{unit ? ` ${unit}` : ""}</b>}
    </label>
  );
}
function Modal({
  title,
  children,
  onClose,
}: {
  title: string;
  children: ReactNode;
  onClose: () => void;
}) {
  return (
    <div className="modal-backdrop" role="dialog" aria-modal="true">
      <div className="modal">
        <div className="modal-head">
          <div className="modal-icon">
            <Icon name="alert" />
          </div>
          <h2>{title}</h2>
          <button onClick={onClose}>
            <Icon name="close" />
          </button>
        </div>
        <div className="modal-body">{children}</div>
      </div>
    </div>
  );
}
function DataTable({ type, rows }: { type: "telemetry" | "logs"; rows: string[][] }) {
  return (
    <div className="table-wrap">
      <table>
        <thead>
          <tr>
            {(type === "telemetry"
              ? ["Timestamp (UTC)", "Satellite", "Parameter", "Reading", "Integrity"]
              : ["Timestamp (UTC)", "Level", "Service", "Message", "Event ID"]
            ).map((h) => (
              <th key={h}>{h}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((r, i) => (
            <tr key={i}>
              {r.map((v, j) => (
                <td key={j}>
                  {j === 1 && type === "logs" ? (
                    <span className={`log-level ${v.toLowerCase()}`}>{v}</span>
                  ) : (
                    v
                  )}
                </td>
              ))}
            </tr>
          ))}
          {!rows.length && <tr><td colSpan={5} className="empty-cell">No records are available.</td></tr>}
        </tbody>
      </table>
    </div>
  );
}

function GroundStationDashboard() {
  const [page, setPage] = useState<Page>("overview");
  const [collapsed, setCollapsed] = useState(false);
  const [mobileOpen, setMobileOpen] = useState(false);
  const [activeSatellite, setActiveSatellite] = useState<Satellite | null>(null);
  const [dashboard, setDashboard] = useState<Dashboard | null>(null);
  const [alertRecords, setAlertRecords] = useState<AlertRecord[]>([]);
  const [events, setEvents] = useState<EventRecord[]>([]);
  const [commands, setCommands] = useState<CommandRecord[]>([]);
  const [stationConfiguration, setStationConfiguration] = useState<StationConfiguration | null>(null);
  const [apiConnected, setApiConnected] = useState(false);
  const [streamConnected, setStreamConnected] = useState(false);
  const [apiError, setApiError] = useState("");
  const [refreshKey, setRefreshKey] = useState(0);
  const [time, setTime] = useState(new Date());
  const refreshGate = useRef(createLatestRequestGate());
  const refresh = useCallback(async () => {
    const request = refreshGate.current.begin();
    try {
      const [nextDashboard, nextAlerts, nextEvents, nextCommands, nextConfiguration] = await Promise.all([
        api.dashboard(), api.alerts(), api.events(), api.commands(), api.stationConfiguration(),
      ]);
      if (!refreshGate.current.isLatest(request)) return;
      setDashboard(nextDashboard);
      setAlertRecords(nextAlerts.alerts);
      setEvents(nextEvents.events);
      setCommands((current) => mergeCommandRecords(current, nextCommands.commands));
      setStationConfiguration(nextConfiguration);
      setApiConnected(true);
      setApiError("");
    } catch (reason) {
      if (!refreshGate.current.isLatest(request)) return;
      setApiConnected(false);
      setApiError(reason instanceof Error ? reason.message : "Ground Station API unavailable");
    }
  }, []);
  const refreshAfterMutation = useCallback(() => {
    setRefreshKey((current) => current + 1);
    void refresh();
  }, [refresh]);
  useEffect(() => {
    void refresh();
    let timer = 0;
    const closeStream = subscribeToEvents(() => {
      if (timer) return;
      timer = window.setTimeout(() => {
        timer = 0;
        void refresh();
      }, 500);
    }, setStreamConnected);
    const poll = window.setInterval(() => {
      setRefreshKey((current) => current + 1);
      void refresh();
    }, 15_000);
    return () => {
      closeStream();
      window.clearTimeout(timer);
      window.clearInterval(poll);
    };
  }, [refresh]);
  useEffect(() => {
    const i = setInterval(() => setTime(new Date()), 1000);
    return () => clearInterval(i);
  }, []);
  const satellites = dashboard?.satellites.map(toSatellite) ?? [];
  const selectedSatellite = activeSatellite
    ? satellites.find((satellite) => satellite.id === activeSatellite.id) ?? activeSatellite
    : null;
  const alertFeedRows = useMemo(() => alertRecords.map(toUiAlert), [alertRecords]);
  const eventRows = useMemo(() => events.map(toUiEvent), [events]);
  const alertRows = useMemo(() => {
    const rows = [...alertFeedRows];
    const includedIds = new Set(rows.map((row) => row.id));
    eventRows.forEach((row) => {
      if (!includedIds.has(row.id)) {
        includedIds.add(row.id);
        rows.push(row);
      }
    });
    return rows.sort((a, b) => b.createdAt.localeCompare(a.createdAt));
  }, [alertFeedRows, eventRows]);
  const title = selectedSatellite
    ? `${selectedSatellite.id} Dashboard`
    : navItems.find((n) => n.key === page)?.label;
  const content = useMemo(() => {
    if (selectedSatellite)
      return (
        <SatelliteDashboard
          satellite={selectedSatellite}
          refreshKey={refreshKey}
          events={events}
          commands={commands}
          onUpdated={refreshAfterMutation}
          onBack={() => {
            setActiveSatellite(null);
            setPage("overview");
          }}
        />
      );
    if (page === "overview")
      return <Overview openSatellite={setActiveSatellite} goCommands={() => setPage("commands")} goSatellites={() => setPage("satellites")} satellites={satellites} alerts={alertRows} dashboard={dashboard} refreshKey={refreshKey} apiConnected={apiConnected} streamConnected={streamConnected} />;
    if (page === "satellites") return <SatellitesPage openSatellite={setActiveSatellite} satellites={satellites} />;
    if (page === "telemetry") return <TelemetryPage satellites={satellites} refreshKey={refreshKey} streamConnected={streamConnected} />;
    if (page === "alerts") return <AlertsPage alerts={alertFeedRows} events={eventRows} satellites={satellites} onUpdated={refreshAfterMutation} />;
    if (page === "commands") return <CommandCenter satellites={satellites} commands={commands} onUpdated={refreshAfterMutation} />;
    if (page === "configuration") return <ConfigurationPage configuration={stationConfiguration} onUpdated={refreshAfterMutation} />;
    return <LogsPage events={events} />;
  }, [page, selectedSatellite, refreshKey, events, eventRows, commands, refreshAfterMutation, satellites, alertRows, alertFeedRows, dashboard, apiConnected, streamConnected, stationConfiguration]);
  const navigate = (p: Page) => {
    setPage(p);
    setActiveSatellite(null);
    setMobileOpen(false);
  };
  return (
    <div className="app-shell">
      <aside className={`${collapsed ? "collapsed" : ""} ${mobileOpen ? "mobile-open" : ""}`}>
        <div className="brand">
          <div className="brand-mark">
            <span />
            <i />
            <b />
          </div>
          <div>
            <strong>ORBITAL</strong>
            <span>GROUND STATION</span>
          </div>
          <button onClick={() => setCollapsed(!collapsed)}>
            <Icon name="chevron" />
          </button>
        </div>
        <nav>
          <span className="nav-label">MISSION CONTROL</span>
          {navItems.map((n) => (
            <button
              key={n.key}
              className={page === n.key && !selectedSatellite ? "active" : ""}
              onClick={() => navigate(n.key)}
            >
              <Icon name={n.icon} />
              <span>{n.label}</span>
              {n.key === "alerts" && <em>{alertRecords.length}</em>}
            </button>
          ))}
        </nav>
        <div className="side-bottom">
          <div className="connection">
            <div className="radar">
              <i />
              <span />
            </div>
            <section>
              <span>SYSTEM CONNECTION</span>
              <b>{apiConnected ? "Ground Station Online" : "Ground Station Unavailable"}</b>
              <small>{apiConnected ? (streamConnected ? "REST and SSE connected" : "REST connected · SSE reconnecting") : "Waiting for API"}</small>
            </section>
          </div>
          <div className="profile">
              <div>GS</div>
            <section>
              <b>Ground Station</b>
              <span>System operator</span>
            </section>
            <Icon name="chevron" size={15} />
          </div>
        </div>
      </aside>
      {mobileOpen && (
        <button
          className="mobile-overlay"
          onClick={() => setMobileOpen(false)}
          aria-label="Close menu"
        />
      )}
      <div className="main-shell">
        <header>
          <div className="top-title">
            <button className="mobile-menu" onClick={() => setMobileOpen(true)}>
              <Icon name="menu" />
            </button>
            <div>
              <span>MISSION CONTROL / {selectedSatellite ? "SATELLITES" : page.toUpperCase()}</span>
              <h1>{title}</h1>
            </div>
          </div>
          <div className="top-actions">
            <div className="utc">
              <Icon name="clock" />
              <div>
                <span>UTC SYSTEM TIME</span>
                <b>{time.toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" })}</b>
              </div>
            </div>
            <div className="gs-status">
              <i />
              <div>
                <span>{dashboard?.station.stationId ?? "GROUND STATION"}</span>
                <b>{apiConnected ? "CONNECTED" : "DISCONNECTED"}</b>
              </div>
            </div>
            <button className="notification">
              <Icon name="bell" />
              <i>{alertRecords.length}</i>
            </button>
            <button className="avatar">AC</button>
          </div>
        </header>
        <main>
          {apiError && <div className="error-banner" role="status">Ground Station API: {apiError}</div>}
          {content}
          <footer>
            <span>ORBITAL Ground Station</span>
            <span>REST API v1 · TCP commands · UDP telemetry · SSE live updates</span>
          </footer>
        </main>
      </div>
    </div>
  );
}

export default function App() {
  const mode = new URLSearchParams(window.location.search).get("mode");
  return mode === "satellite" ? <SatelliteDeviceApp /> : <GroundStationDashboard />;
}
