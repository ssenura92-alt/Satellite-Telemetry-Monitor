import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import { api, subscribeToEvents, type CommandRecord, type ManualTelemetryValues, type SatelliteConfiguration, type SatelliteView } from "./api";
import { createLatestRequestGate, satelliteConnectionLabel } from "./dashboardState";
import {
  isAssignedSatelliteEvent,
  isSatelliteId,
  loadSatelliteIdentity,
  resetSatelliteIdentity,
  saveSatelliteIdentity,
  satelliteIdOptions,
  type SatelliteDeviceConfiguration,
  type SatelliteId,
} from "./deviceConfig";

const defaultSatelliteConfiguration: SatelliteConfiguration = {
  telemetryIntervalMs: 1000,
  heartbeatIntervalMs: 2000,
  minimumTemperature: 20,
  maximumTemperature: 80,
  simulatedBatteryLevel: 80,
  simulatedSignalStrength: 75,
  telemetryMode: "MANUAL",
};

function relativeTime(timestamp: string | null | undefined, now: number) {
  if (!timestamp) return "No communication received";
  const date = new Date(timestamp).getTime();
  if (!Number.isFinite(date)) return "Time unavailable";
  const seconds = Math.max(0, Math.floor((now - date) / 1000));
  if (seconds < 60) return `${seconds} seconds ago`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)} minutes ago`;
  return `${Math.floor(seconds / 3600)} hours ago`;
}

function formatTime(timestamp: string | null | undefined) {
  if (!timestamp) return "—";
  const value = new Date(timestamp);
  return Number.isNaN(value.getTime()) ? "—" : value.toLocaleTimeString("en-GB", { hour12: false, timeZone: "UTC" }) + " UTC";
}

function numberText(value: number | null | undefined, digits = 1) {
  return value == null || !Number.isFinite(value) ? "—" : value.toFixed(digits);
}

function ErrorMessage({ children }: { children: string }) {
  return <div className="device-error" role="alert">{children}</div>;
}

export default function SatelliteDeviceApp() {
  const [configuration, setConfiguration] = useState<SatelliteDeviceConfiguration | null>(null);
  const [draft, setDraft] = useState<SatelliteId | "">("");
  const [editingDevice, setEditingDevice] = useState(false);
  const [loadingDevice, setLoadingDevice] = useState(true);
  const [deviceError, setDeviceError] = useState("");
  const [deviceSaving, setDeviceSaving] = useState(false);
  const [satellite, setSatellite] = useState<SatelliteView | null>(null);
  const [connecting, setConnecting] = useState(false);
  const [disconnecting, setDisconnecting] = useState(false);
  const [effectiveConfiguration, setEffectiveConfiguration] = useState<SatelliteConfiguration>(defaultSatelliteConfiguration);
  const [configDraft, setConfigDraft] = useState<SatelliteConfiguration>(defaultSatelliteConfiguration);
  const [editingSatellite, setEditingSatellite] = useState(false);
  const [connectionError, setConnectionError] = useState("");
  const [streamConnected, setStreamConnected] = useState(false);
  const [command, setCommand] = useState<CommandRecord | null>(null);
  const [manualCommand, setManualCommand] = useState<CommandRecord | null>(null);
  const [manualDraft, setManualDraft] = useState<ManualTelemetryValues>({ temperature: 25, battery: 80, altitude: 400, velocity: 7, signalStrength: 75 });
  const [editingManual, setEditingManual] = useState(false);
  const [manualError, setManualError] = useState("");
  const [applyingManual, setApplyingManual] = useState(false);
  const [configError, setConfigError] = useState("");
  const [applying, setApplying] = useState(false);
  const [clock, setClock] = useState(Date.now());
  const refreshGate = useRef(createLatestRequestGate());
  const assignedSatelliteId = useRef<string | null>(null);
  assignedSatelliteId.current = configuration?.satelliteId ?? null;

  useEffect(() => {
    const satelliteId = loadSatelliteIdentity();
    const saved = satelliteId ? { satelliteId } : null;
    setConfiguration(saved);
    setDraft(satelliteId ?? "");
    setEditingDevice(!saved);
    setLoadingDevice(false);
  }, []);

  const refreshSatellite = useCallback(async () => {
    if (!configuration) return;
    const satelliteId = configuration.satelliteId;
    const request = refreshGate.current.begin();
    try {
      const result = await api.satellites();
      if (!refreshGate.current.isLatest(request) || assignedSatelliteId.current !== satelliteId) return;
      const currentSatellite = result.satellites.find((item) => item.id === satelliteId) ?? null;
      setSatellite(currentSatellite);
      if (currentSatellite) setEffectiveConfiguration(currentSatellite.configuration ?? defaultSatelliteConfiguration);
      setConnectionError("");
    } catch (error) {
      if (!refreshGate.current.isLatest(request) || assignedSatelliteId.current !== satelliteId) return;
      setSatellite(null);
      setConnectionError(error instanceof Error ? error.message : "Could not load satellite status");
    }
  }, [configuration]);

  useEffect(() => {
    if (!configuration) return;
    void refreshSatellite();
    const poll = window.setInterval(() => void refreshSatellite(), 1500);
    let refreshTimer = 0;
    const closeStream = subscribeToEvents((_type, event) => {
      if (!isAssignedSatelliteEvent(configuration.satelliteId, event) || refreshTimer) return;
      refreshTimer = window.setTimeout(() => {
        refreshTimer = 0;
        void refreshSatellite();
      }, 250);
    }, setStreamConnected);
    return () => {
      refreshGate.current.begin();
      window.clearInterval(poll);
      window.clearTimeout(refreshTimer);
      closeStream();
    };
  }, [configuration, refreshSatellite]);

  useEffect(() => {
    if (!satellite || editingSatellite || applying) return;
    setConfigDraft(effectiveConfiguration);
  }, [satellite, effectiveConfiguration, editingSatellite, applying]);

  useEffect(() => {
    const telemetry = satellite?.latestTelemetry;
    if (!editingManual && telemetry) {
      setManualDraft({ temperature: telemetry.temperature, battery: telemetry.battery,
        altitude: telemetry.altitude, velocity: telemetry.velocity, signalStrength: telemetry.signalStrength });
    }
  }, [satellite, editingManual]);

  useEffect(() => {
    const interval = window.setInterval(() => setClock(Date.now()), 1000);
    return () => window.clearInterval(interval);
  }, []);

  const saveDevice = async (event: FormEvent) => {
    event.preventDefault();
    setDeviceError("");
    if (!isSatelliteId(draft)) {
      setDeviceError("Choose SAT-01, SAT-02 or SAT-03.");
      return;
    }
    if (configuration?.satelliteId !== draft && satellite?.connected) {
      setDeviceError("Disconnect this satellite before changing the browser assignment.");
      return;
    }
    setDeviceSaving(true);
    try {
      saveSatelliteIdentity(draft);
      const saved = { satelliteId: draft };
      if (configuration?.satelliteId !== draft) {
        setSatellite(null);
        setCommand(null);
        setEffectiveConfiguration(defaultSatelliteConfiguration);
        setConfigDraft(defaultSatelliteConfiguration);
      }
      setConfiguration(saved);
      setDraft(draft);
      setEditingDevice(false);
      setDeviceError("");
    } catch (error) {
      setDeviceError(error instanceof Error ? error.message : "Could not save device configuration");
    } finally {
      setDeviceSaving(false);
    }
  };

  const resetDevice = async () => {
    if (satellite?.connected) {
      setDeviceError("Disconnect this satellite before resetting the browser assignment.");
      return;
    }
    if (!window.confirm("Reset this browser's saved satellite assignment?")) return;
    setDeviceSaving(true);
    setDeviceError("");
    try {
      resetSatelliteIdentity();
      setConfiguration(null);
      setDraft("");
      setEditingDevice(true);
      setSatellite(null);
    } catch (error) {
      setDeviceError(error instanceof Error ? error.message : "Could not reset device configuration");
    } finally {
      setDeviceSaving(false);
    }
  };

  const connectSatellite = async () => {
    if (!configuration || satellite?.connected || connecting) return;
    setConnecting(true);
    setConnectionError("");
    try {
      const result = await api.startSatelliteSimulation(configuration.satelliteId);
      if (!result.running) throw new Error("The Ground Station did not confirm the satellite connection.");
      await refreshSatellite();
    } catch (error) {
      setConnectionError(error instanceof Error ? error.message : "The satellite could not connect to the Ground Station.");
    } finally {
      setConnecting(false);
    }
  };

  const disconnectSatellite = async () => {
    if (!configuration || !satellite?.connected || disconnecting) return;
    setDisconnecting(true);
    setConnectionError("");
    try {
      await api.stopSatelliteSimulation(configuration.satelliteId);
      await refreshSatellite();
    } catch (error) {
      setConnectionError(error instanceof Error ? error.message : "The satellite could not disconnect from the Ground Station.");
    } finally {
      setDisconnecting(false);
    }
  };

  const applyConfiguration = async (event: FormEvent) => {
    event.preventDefault();
    if (!configuration || !satellite?.connected || applying) return;
    if (configDraft.telemetryIntervalMs < 100 || configDraft.telemetryIntervalMs > 60000
      || configDraft.heartbeatIntervalMs < 250 || configDraft.heartbeatIntervalMs > 60000
      || configDraft.minimumTemperature < -100 || configDraft.maximumTemperature > 150
      || configDraft.minimumTemperature >= configDraft.maximumTemperature
      || configDraft.simulatedBatteryLevel < 0 || configDraft.simulatedBatteryLevel > 100
      || configDraft.simulatedSignalStrength < 0 || configDraft.simulatedSignalStrength > 100) {
      setConfigError("Check the allowed ranges and ensure minimum temperature is below maximum temperature.");
      return;
    }
    setApplying(true);
    setConfigError("");
    setCommand(null);
    setEditingSatellite(false);
    try {
      let current = (await api.updateSatelliteConfiguration(configuration.satelliteId, configDraft)).command;
      setCommand(current);
      const deadline = Date.now() + 8000;
      while (current.status === "PENDING" && Date.now() < deadline) {
        await new Promise((resolve) => window.setTimeout(resolve, 300));
        current = (await api.command(current.commandId)).command;
        setCommand(current);
      }
      if (current.status === "ACKNOWLEDGED") {
        const result = await api.satellite(configuration.satelliteId);
        setSatellite(result.satellite);
        setEffectiveConfiguration(result.satellite.configuration);
        setConfigDraft(result.satellite.configuration);
      } else {
        setEditingSatellite(true);
        void refreshSatellite();
      }
    } catch (error) {
      setConfigError(error instanceof Error ? error.message : "The configuration request could not be completed.");
      setEditingSatellite(true);
    } finally {
      setApplying(false);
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
    if (!configuration || !satellite?.connected || satellite.telemetryPaused || applyingManual) return;
    setApplyingManual(true);
    setManualError("");
    setManualCommand(null);
    try {
      let current = (await api.submitManualTelemetry(configuration.satelliteId, manualDraft)).command;
      setManualCommand(current);
      const deadline = Date.now() + 8000;
      while (current.status === "PENDING" && Date.now() < deadline) {
        await new Promise((resolve) => window.setTimeout(resolve, 300));
        current = (await api.command(current.commandId)).command;
        setManualCommand(current);
      }
      if (current.status === "ACKNOWLEDGED") setEditingManual(false);
      await refreshSatellite();
    } catch (error) {
      setManualError(error instanceof Error ? error.message : "Manual telemetry could not be submitted.");
    } finally {
      setApplyingManual(false);
    }
  };

  if (loadingDevice) {
    return <div className="device-screen"><div className="device-loading">Loading this browser’s satellite assignment…</div></div>;
  }

  if (!configuration || editingDevice) {
    return (
      <div className="device-screen">
        <header className="device-header">
          <div className="device-brand-mark">◉</div>
          <div><strong>Satellite Telemetry Monitor</strong><span>BROWSER DEVICE SETUP</span></div>
          {configuration && <button className="device-text-button" onClick={() => { setDraft(configuration.satelliteId); setEditingDevice(false); setDeviceError(""); }}>Back to dashboard</button>}
        </header>
        <main className="device-setup-wrap">
          <form className="device-panel device-setup-form" onSubmit={(event) => void saveDevice(event)}>
            <div className="device-eyebrow">BROWSER ASSIGNMENT</div>
            <h1>{configuration ? "Change Satellite Assignment" : "Assign This Browser"}</h1>
            <p className="device-lead">Choose the satellite dashboard assigned to this browser. Saving the assignment does not connect or register a satellite.</p>
            <label className="device-field">
              <span>Satellite ID</span>
              <select value={draft} onChange={(event) => { setDraft(event.target.value as SatelliteId | ""); setDeviceError(""); }} disabled={deviceSaving}>
                <option value="" disabled>Choose a satellite ID</option>
                {satelliteIdOptions.map((id) => <option key={id} value={id}>{id}</option>)}
              </select>
              <small>This browser will remember the selected satellite on this site.</small>
            </label>
            {deviceError && <ErrorMessage>{deviceError}</ErrorMessage>}
            <button className="device-primary-button" type="submit" disabled={deviceSaving}>
              {deviceSaving ? "Saving…" : "Save Assignment"}
            </button>
            {configuration && <button className="device-reset-button" type="button" onClick={() => void resetDevice()} disabled={deviceSaving}>Reset Satellite Assignment</button>}
          </form>
        </main>
      </div>
    );
  }

  const telemetry = satellite?.latestTelemetry;
  const online = Boolean(satellite?.connected && satellite?.status === "ONLINE");
  const degraded = satellite?.status === "DEGRADED" || satellite?.status === "PAUSED";
  const connectionLabel = !satellite ? "NOT REGISTERED"
    : satelliteConnectionLabel(satellite.connected, satellite.status, satellite.recovering);
  const connectionTone = satellite?.status === "OFFLINE" || !satellite?.connected ? "offline" : online ? "online" : "degraded";
  const heartbeatState = !satellite?.lastHeartbeatAt ? "Not received" : satellite.heartbeatFresh ? "Receiving" : "Overdue";
  const metrics = [
    { label: "Temperature", value: telemetry ? `${numberText(telemetry.temperature)} °C` : "—", tone: "amber" },
    { label: "Battery level", value: telemetry ? `${numberText(telemetry.battery, 0)}%` : "—", tone: "green" },
    { label: "Altitude", value: telemetry ? `${numberText(telemetry.altitude)} km` : "—", tone: "blue" },
    { label: "Velocity", value: telemetry ? `${numberText(telemetry.velocity, 2)} km/s` : "—", tone: "violet" },
    { label: "Signal strength", value: telemetry ? `${numberText(telemetry.signalStrength, 0)}%` : "—", tone: "cyan" },
  ];

  return (
    <div className="device-screen">
      <header className="device-header">
        <div className="device-brand-mark">◉</div>
        <div><strong>Satellite Telemetry Monitor</strong><span>DEVICE DASHBOARD</span></div>
        <div className="device-header-actions">
          <span className={`device-stream-state ${streamConnected ? "is-live" : ""}`}><i />{streamConnected ? "SSE CONNECTED" : "RECONNECTING"}</span>
          <button className="device-text-button" onClick={() => { setDraft(configuration.satelliteId); setEditingDevice(true); setDeviceError(""); }}>Device settings</button>
        </div>
      </header>
      <main className="device-dashboard">
        <div className="device-page-title">
          <div><span>ASSIGNED SATELLITE</span><h1>{configuration.satelliteId}</h1></div>
          <div className="device-header-actions">
            <div className={`device-connection-pill ${connectionTone}`}><i />{connectionLabel}</div>
            {satellite?.connected
              ? <button className="device-secondary-button" type="button" onClick={() => void disconnectSatellite()} disabled={disconnecting}>{disconnecting ? "Disconnecting…" : "Disconnect"}</button>
              : <button className="device-primary-button" type="button" onClick={() => void connectSatellite()} disabled={connecting}>{connecting ? "Connecting…" : "Connect"}</button>}
          </div>
        </div>
        {connectionError && <ErrorMessage>{connectionError}</ErrorMessage>}
        {!satellite && !connectionError && <div className="device-info">This satellite is not registered yet. Click Connect to start its simulated Java client on the Ground Station laptop.</div>}
        <section className="device-status-grid">
          <article className="device-status-card">
            <span>CONNECTION STATUS</span><strong className={online ? "positive" : degraded ? "degraded" : "negative"}>{connectionLabel}</strong>
            <small>{satellite?.remoteAddress ?? "Waiting for Ground Station"}</small>
          </article>
          <article className="device-status-card">
            <span>LAST COMMUNICATION</span><strong>{relativeTime(satellite?.lastSeenAt, clock)}</strong>
            <small>{formatTime(satellite?.lastSeenAt)}</small>
          </article>
          <article className="device-status-card">
            <span>HEARTBEAT STATUS</span><strong className={heartbeatState === "Receiving" ? "positive" : "negative"}>{heartbeatState}</strong>
            <small>{formatTime(satellite?.lastHeartbeatAt)}</small>
          </article>
          <article className="device-status-card">
            <span>TELEMETRY MODE / STATE</span><strong>{satellite?.telemetryPaused ? "PAUSED" : satellite?.configuration.telemetryMode ?? "MANUAL"}</strong>
            <small>{satellite?.telemetryPaused ? `${satellite.configuration.telemetryMode} mode is suspended; heartbeat continues` : `Telemetry ${satellite?.telemetryFresh ? "fresh" : "stale"}; TCP ${satellite?.connected ? "connected" : "disconnected"}`}</small>
          </article>
        </section>
        <section className="device-metric-grid">
          {metrics.map((metric) => (
            <article className="device-metric-card" key={metric.label}>
              <span className={`device-metric-icon ${metric.tone}`}>◌</span>
              <span>{metric.label}</span>
              <strong>{metric.value}</strong>
            <small>{telemetry ? `${satellite?.telemetryFresh ? "Updated" : "Last reading · STALE"} ${relativeTime(telemetry.timestamp, clock)}` : "Waiting for telemetry"}</small>
            </article>
          ))}
        </section>
        <section className="device-panel device-remote-config">
          <div className="device-panel-heading">
            <div><span>REMOTE CONTROL</span><h2>Satellite configuration</h2></div>
            {!editingSatellite && <button className="device-secondary-button" onClick={() => { setConfigDraft(effectiveConfiguration); setEditingSatellite(true); setConfigError(""); }}>Edit configuration</button>}
          </div>
          <p className="device-lead">Updates are sent to {configuration.satelliteId} through the Ground Station and become effective only after its acknowledgement.</p>
          <form onSubmit={(event) => void applyConfiguration(event)}>
            <div className="device-config-grid">
              <label className="device-field">
                <span>Telemetry mode</span>
                <select value={configDraft.telemetryMode} disabled={!editingSatellite || applying || !satellite?.connected}
                  onChange={(event) => setConfigDraft((previous) => ({ ...previous, telemetryMode: event.target.value as SatelliteConfiguration["telemetryMode"] }))}>
                  <option value="MANUAL">Manual</option><option value="SIMULATION">Simulation</option>
                </select>
              </label>
              {configDraft.telemetryMode === "SIMULATION" && ([
                ["Telemetry transmission interval", "telemetryIntervalMs", "ms", 100, 60000],
                ["Heartbeat interval", "heartbeatIntervalMs", "ms", 250, 60000],
                ["Minimum temperature", "minimumTemperature", "°C", -100, 150],
                ["Maximum temperature", "maximumTemperature", "°C", -100, 150],
                ["Simulated battery level", "simulatedBatteryLevel", "%", 0, 100],
                ["Simulated signal strength", "simulatedSignalStrength", "%", 0, 100],
              ] as const).map(([label, key, unit, min, max]) => (
                <label className="device-field" key={key}>
                  <span>{label}</span>
                  <div className="device-input-with-unit">
                    <input type="number" step="any" min={min} max={max} value={configDraft[key]} disabled={!editingSatellite || applying || !satellite?.connected} onChange={(event) => setConfigDraft((previous) => ({ ...previous, [key]: Number(event.target.value) }))} />
                    <em>{unit}</em>
                  </div>
                </label>
              ))}
            </div>
            {configError && <ErrorMessage>{configError}</ErrorMessage>}
            {command && (
              <div className={`device-command-state ${command.status.toLowerCase()}`} role="status">
                <i />
                <div><strong>{command.status === "PENDING" ? "Configuration update pending" : command.status === "ACKNOWLEDGED" ? "Configuration acknowledged" : `Configuration ${command.status.toLowerCase()}`}</strong>
                  <span>{command.status === "PENDING" ? `Waiting for ${configuration.satelliteId} to acknowledge command ${command.commandId}.` : command.status === "ACKNOWLEDGED" ? `Satellite confirmed the update with ${command.ackStatus ?? "ACK"}.` : command.error ?? command.ackStatus ?? "The Ground Station did not confirm this update."}</span>
                </div>
              </div>
            )}
            {editingSatellite && (
              <div className="device-form-actions">
                <button className="device-secondary-button" type="button" onClick={() => { setEditingSatellite(false); setConfigDraft(effectiveConfiguration); }}>Cancel</button>
                <button className="device-primary-button" type="submit" disabled={applying || !satellite?.connected}>{applying ? "Waiting for acknowledgement…" : "Apply Changes"}</button>
              </div>
            )}
            {!online && <div className="device-info">Connect this satellite to the Ground Station before applying remote configuration.</div>}
          </form>
          {satellite?.configuration.telemetryMode === "MANUAL" && <form className="device-manual-form" onSubmit={(event) => void applyManualTelemetry(event)}>
            <div className="device-panel-heading"><div><span>MANUAL MODE</span><h2>Telemetry values</h2></div></div>
            <p className="device-lead">Manual mode sends only submitted readings. Pause suspends all telemetry transmission, including manual submissions, while heartbeat continues.</p>
            <div className="device-config-grid">
              {([
                ["Temperature", "temperature", "°C", -100, 150],
                ["Battery level", "battery", "%", 0, 100],
                ["Altitude", "altitude", "km", 0, 100000],
                ["Velocity", "velocity", "km/s", 0, 100],
                ["Signal strength", "signalStrength", "%", 0, 100],
              ] as const).map(([label, key, unit, min, max]) => <label className="device-field" key={key}><span>{label}</span><div className="device-input-with-unit"><input type="number" step="any" min={min} max={max} value={manualDraft[key]} disabled={!editingManual || applyingManual || !satellite.connected} onChange={(event) => setManualDraft((previous) => ({ ...previous, [key]: Number(event.target.value) }))} /><em>{unit}</em></div></label>)}
            </div>
            {manualError && <ErrorMessage>{manualError}</ErrorMessage>}
            {satellite.telemetryPaused && <div className="device-info">Telemetry is paused. Resume this satellite from the Ground Station Command Center before applying readings.</div>}
            {manualCommand && <div className={`device-command-state ${manualCommand.status.toLowerCase()}`} role="status"><i /><div><strong>Manual telemetry {manualCommand.status.toLowerCase()}</strong><span>{manualCommand.status === "PENDING" ? `Waiting for ${configuration?.satelliteId} to acknowledge command ${manualCommand.commandId}.` : manualCommand.error ?? manualCommand.ackStatus ?? "Telemetry update complete."}</span></div></div>}
            <div className="device-form-actions">{!editingManual ? <button className="device-secondary-button" type="button" onClick={() => { setEditingManual(true); setManualError(""); }}>Edit telemetry</button> : <><button className="device-secondary-button" type="button" onClick={() => { setEditingManual(false); setManualError(""); }}>Cancel</button><button className="device-primary-button" type="submit" disabled={applyingManual || !satellite.connected || satellite.telemetryPaused}>{applyingManual ? "Waiting for acknowledgement…" : "Save / Apply telemetry"}</button></>}</div>
          </form>}
        </section>
        <footer className="device-footer"><span>Ground Station API via REST and SSE</span><span>{streamConnected ? "Event stream connected" : "REST polling active"}</span></footer>
      </main>
    </div>
  );
}
