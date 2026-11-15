# Network Protocol Specification
## Satellite Ground Station & Telemetry Management System

### 1. Overview

This document defines the communication protocol between the Ground Station and satellite clients.

Communication uses:
- TCP for satellite registration and remote commands.
- UDP for telemetry and heartbeat transmission.
- JSON for message formatting.

### 2. Network Configuration

| Setting | Value |
|---|---|
| TCP Port | 6000 |
| UDP Port | 5001 |
| Host (local testing) | localhost |
| Satellite IDs | `SAT-` followed by two digits |
| Telemetry interval | 1 second |
| Heartbeat interval | 2 seconds |
| Offline timeout | 5 seconds |
| Message format | JSON |

The default ports are retained for compatibility. Temporary overrides use the Java system properties `satellite.tcp.port` and `satellite.udp.port`.

### 3. TCP Communication

TCP is used for satellite registration, remote commands and acknowledgements.

#### 3.1 Satellite Registration

When a satellite connects, it sends a registration message.

Example:

```json
{
  "type": "REGISTER",
  "satelliteId": "SAT-01"
}
```

The Ground Station validates the message and registers the satellite ID.

#### 3.2 Remote Commands

The Ground Station sends commands to a selected satellite.

Example:

```json
{
  "type": "COMMAND",
  "satelliteId": "SAT-01",
  "commandId": "f48f0d46-51f4-4acf-bd3e-85e2c67ea1c8",
  "command": "RESTART"
}
```

Command identifiers are unique per request and are included in the acknowledgement.

#### 3.3 Remote Configuration

The Ground Station sends a configuration update to the selected connected satellite over the
existing TCP session.

```json
{
  "type": "CONFIG_UPDATE",
  "satelliteId": "SAT-01",
  "commandId": "b8ce9584-974b-4a74-8c20-a0e8c29b3ab4",
  "config": {
    "telemetryIntervalMs": 1000,
    "heartbeatIntervalMs": 2000,
    "minimumTemperature": -20,
    "maximumTemperature": 45,
    "simulatedBatteryLevel": 80,
    "simulatedSignalStrength": 75
  }
}
```

The satellite validates and applies the values before returning an ACK with the same
`commandId`. The Ground Station treats the configuration as effective only after a `SUCCESS`
ACK. A rejected or timed-out request leaves the last confirmed configuration unchanged.

#### 3.4 Command Acknowledgement

After processing a command, the satellite sends an acknowledgement.

Example:

```json
{
  "type": "ACK",
  "satelliteId": "SAT-01",
  "commandId": "f48f0d46-51f4-4acf-bd3e-85e2c67ea1c8",
  "status": "SUCCESS"
}
```

Possible statuses:
- SUCCESS
- FAILED

The current implementation has successfully tested command delivery and ACK reception.

TCP messages use newline-delimited JSON.

### 4. UDP Communication

UDP is used for periodic telemetry and heartbeat transmission.

#### 4.1 Telemetry Message

Example:

```json
{
  "type": "TELEMETRY",
  "satelliteId": "SAT-01",
  "temperature": 35.5,
  "battery": 85,
  "altitude": 420,
  "velocity": 7.6,
  "signalStrength": 90
}
```

Telemetry fields:
- temperature: Simulated satellite temperature.
- battery: Battery percentage.
- altitude: Simulated altitude.
- velocity: Simulated velocity.
- signalStrength: Signal strength percentage.

Transmission interval: 1 second.

#### 4.2 Heartbeat Message

Proposed format:

```json
{
  "type": "HEARTBEAT",
  "satelliteId": "SAT-01"
}
```

Transmission interval: 2 seconds.

The Ground Station monitoring component should identify inactive satellites when no telemetry or heartbeat is received for 5 seconds.

### 5. Remote Command Types

Supported commands:

| Command | Description |
|---|---|
| RESTART | Reset the satellite simulation configuration to its client defaults and resume telemetry |
| STATUS | Report that a status request was received |
| PAUSE | Pause telemetry transmission |
| RESUME | Resume telemetry transmission |

Command delivery is recorded in memory by command ID and progresses through PENDING, ACKNOWLEDGED, FAILED or TIMEOUT. The command ACK confirms command processing; STATUS does not currently return a structured status payload.

### 6. Shared Satellite State

The Ground Station exposes a thread-safe shared satellite state containing:

| Field | Description |
|---|---|
| satelliteId | Unique satellite identifier |
| socket | Active TCP connection |
| connected | Connection status |
| latestTelemetry | Most recent telemetry values |
| lastHeartbeatTime | Time of last heartbeat |
| lastTelemetryTime | Time of last telemetry packet |

TCP registration controls which satellite IDs may send UDP packets. A UDP packet is accepted only when its satellite has an active TCP registration and its source address matches the registered client address.

### 7. Team Responsibilities

The root Maven application starts TCP, UDP, the REST API, offline monitoring and CSV logging together. Satellite clients are launched as separate Java processes.

### 8. Integration Notes

- All members use Java 21, Eclipse IDE and Maven.
- All messages use JSON.
- TCP messages are newline-delimited.
- The offline timeout defaults to 5000 ms and can be updated in station configuration at runtime.
- Satellite telemetry and heartbeat intervals and simulation values are updated per satellite over TCP and take effect in confirmed state only after a successful correlated ACK.
- Station defaults apply to new registrations. Updating station defaults does not modify active satellites.
- Alerts are read-only through the initial REST API. No authentication or transport encryption is configured.

The root Maven project is the primary Java build. Runtime overrides are available through
`-Dsatellite.tcp.port` and `-Dsatellite.udp.port`; defaults remain TCP 6000 and UDP 5001.

**Document status:** Implemented TCP/UDP protocol and REST/SSE integration contract.

### 9. REST and Live Events

The HTTP API runs alongside the existing network services under `/api/v1`. It exposes dashboard and satellite views, telemetry history, alerts, events, command submission/history, and station and satellite configuration. `GET /api/v1/stream` emits named Server-Sent Events for live satellite, telemetry, heartbeat, offline, alert, command, and configuration changes.
