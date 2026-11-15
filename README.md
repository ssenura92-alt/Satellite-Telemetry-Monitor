# Satellite Telemetry Monitor

Java 21 Ground Station and satellite simulation clients with TCP registration and commands, UDP telemetry and heartbeats, a Spring REST API, Server-Sent Events (SSE), and a React + TypeScript dashboard.

## Architecture

- The root Maven project builds the Ground Station and Satellite Client.
- The Ground Station accepts satellite registration and commands over TCP. The default TCP port is `6000`.
- Satellites send telemetry and heartbeats to the Ground Station over UDP. The default UDP port is `5001`.
- The REST API and SSE stream run inside the Ground Station process on HTTP port `8080` by default.
- The React dashboard uses REST for requests and SSE for live updates, with periodic REST polling as a fallback.
- Telemetry and event history are written to `logs/` as CSV. API history combines recent in-memory state with those CSV files.

## Prerequisites

- Java 21
- Maven 3.9.x
- Node.js 22 and pnpm 10.34.3, as declared in `frontend/.mise.toml`

## Build and test

Run backend compilation and all Java tests from the repository root:

```powershell
mvn clean test
```

Install frontend dependencies and run its type check and production build:

```powershell
Set-Location frontend
pnpm install --frozen-lockfile
pnpm typecheck
pnpm test
pnpm build
```

The frontend tests cover browser-local satellite identity persistence, reset, and filtering live events by the assigned satellite.

## Run locally

Start the Ground Station and REST API in one terminal from the repository root:

```powershell
mvn spring-boot:run
```

The Ground Station uses TCP `6000`, UDP `5001`, and HTTP `8080`. The default satellite offline timeout is `5000` ms. The frontend host listens on `0.0.0.0:8443` and proxies REST and SSE to `http://127.0.0.1:8080` by default. The proxy target can be set with `API_PROXY_TARGET`.

On the Ground Station laptop, start the React frontend in another terminal:

```powershell
Set-Location frontend
pnpm dev
```

Open `http://localhost:8443`. The Ground Station dashboard remains the default view.

## Four-laptop browser demonstration

Laptop 1 runs the Ground Station, REST API, SSE, frontend host and all three satellite simulations. From the repository root, start the complete demo:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-ground-station.ps1
```

The launcher checks TCP `6000`, UDP `5001`, HTTP `8080`, and TCP `8443` before starting; it reports port owners and never terminates an existing process. It packages the backend and client jars, then opens separate PowerShell windows for the Ground Station/API and frontend. Ground Station startup registers zero satellites. Opening a satellite dashboard and assigning an ID do not start a client. The browser must click **Connect** to start its assigned client through `/api/v1/simulations/{id}` and the existing `SatelliteSimulationSupervisor`. Each connected satellite is a separate `SatelliteClient` instance with an independent TCP registration, UDP sender, telemetry configuration, command stream and ACKs. The clients are simulated on Laptop 1 inside its Ground Station Java process; they are not physically running on Laptops 2, 3 or 4. **Disconnect** stops the selected managed client. Keep the two service windows open. Closing the Ground Station shuts down its managed clients.

Laptop 1 needs Java 21, Maven 3.9.x, Node.js 22 and pnpm 10. Laptops 2, 3 and 4 need only a modern browser and LAN access; they do not need Java, Maven, Node.js, pnpm, Eclipse or copied JAR files.

On Laptop 1, open an elevated PowerShell window and allow the dashboard on the Private LAN:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\configure-ground-station-firewall.ps1
```

The script requires administrator rights, permits inbound TCP `8443` on the Private profile and LocalSubnet only, and is safe to rerun. It removes the older script-owned TCP `6000` and UDP `5001` allow rules if they exist, and does not create replacements. Browser laptops use the frontend proxy and never connect to those satellite protocol ports. It creates no Public-profile rules. Ensure Windows classifies the Wi-Fi network as Private and that all four laptops are on the same Wi-Fi.

Find Laptop 1's Wi-Fi IPv4 address using `ipconfig` and use the address shown by the wireless adapter, not a virtual adapter. Verify access from another laptop with:

```powershell
Test-NetConnection 192.168.1.20 -Port 8443
```

On Laptop 1, verify the API with `Invoke-RestMethod http://localhost:8080/api/v1/dashboard`. From another laptop, verify the same-origin API proxy with `Invoke-RestMethod http://192.168.1.20:8443/api/v1/dashboard` and the frontend with `Invoke-WebRequest http://192.168.1.20:8443/`. UDP does not have a built-in PowerShell connectivity probe; successful telemetry and heartbeat freshness in the dashboards verifies that path.

Open `http://192.168.1.20:8443/?mode=satellite` on Laptops 2, 3 and 4. On first visit, assign SAT-01, SAT-02 or SAT-03 to that browser, then click **Connect**. Each browser stores its own selection in localStorage and filters the dashboard to that satellite. Assignment alone only filters dashboard data; it does not register or start a satellite. Use **Disconnect** to stop the selected client. Browser REST and SSE requests are same-origin through the Vite proxy. Browser laptops connect to Laptop 1 on TCP `8443` only, never TCP `6000` or UDP `5001`. Browser-local identity is for demonstration filtering and is not authentication or access control.

If a simulation cannot register, inspect the Ground Station console and verify TCP `6000` and UDP `5001` are available locally. If a browser page or API request fails, keep both service windows open and verify that Laptop 1's Private firewall profile allows TCP `8443`. If a satellite is DEGRADED or OFFLINE, inspect its separate telemetry and heartbeat freshness indicators. Do not terminate an unrelated process to free a port; choose unused ports or close the owning application yourself.

To open the full Ground Station dashboard from another browser, visit `http://<GROUND-STATION-LAN-IP>:8443/`.

## REST API

The API is rooted at `/api/v1`:

| Method | Endpoint | Purpose |
|---|---|---|
| GET | `/dashboard` | Station summary and satellite status |
| GET | `/satellites` | List registered satellites |
| GET | `/satellites/{id}` | Satellite details and effective configuration |
| GET | `/satellites/{id}/telemetry` | Recent/history samples; accepts `from`, `to`, `parameter`, and `limit` |
| GET | `/telemetry/history` | CSV-backed history; requires `satelliteId`, accepts `limit` |
| GET | `/alerts` | Read-only alerts; accepts `satelliteId`, `severity`, and `limit` |
| GET | `/events` | Event history; accepts `satelliteId` and `limit` |
| GET | `/commands` | Command history; accepts `satelliteId` |
| GET | `/commands/{commandId}` | One correlated command record |
| POST | `/satellites/{id}/commands` | Submit `STATUS`, `PAUSE`, `RESUME`, or `RESTART` |
| GET, PUT | `/configuration` | Read or update station identity, offline timeout, and client defaults |
| GET, PUT | `/satellites/{id}/configuration` | Read or request per-satellite configuration |
| POST | `/satellites/{id}/telemetry/manual` | Submit a range-validated reading while the satellite is in Manual mode |
| POST, DELETE | `/simulations/{id}` | Explicitly connect or stop a local simulated Java client for SAT-01 to SAT-03 |
| GET | `/stream` | SSE updates for `/api/v1/stream` |

Satellite configuration includes a telemetry mode, telemetry and heartbeat intervals, minimum and maximum simulated temperature, simulated battery level, and signal strength. Manual mode is the default. In manual mode, each submitted reading is sent to the selected client over TCP and emitted through the existing UDP telemetry message. A change is applied only after its matching correlated ACK. Simulation mode enables the existing random telemetry generator. The command record is returned with a unique `commandId`; poll `GET /api/v1/commands/{commandId}` for `ACKNOWLEDGED`, `FAILED`, or `TIMEOUT`.

Station network ports are restart-only settings. Station client defaults apply when new satellites register; editing defaults does not overwrite active client configuration. Per-satellite configuration and latest telemetry remain in memory across a client disconnect and are synchronized to a reconnecting client after registration.

## Network overrides

TCP `6000`, UDP `5001`, HTTP `8080`, and offline timeout `5000` ms remain the defaults. To use temporary ports for the Ground Station, set its system properties:

```powershell
mvn spring-boot:run '-Dspring-boot.run.jvmArguments=-Dsatellite.tcp.port=16000 -Dsatellite.udp.port=15001 -DAPI_PORT=18080'
```

For isolated setups, the Ground Station launcher supports restart-only port overrides:

```powershell
.\scripts\start-ground-station.ps1 -TcpPort 16000 -UdpPort 15001 -ApiPort 18080 -FrontendPort 18443
```

The browser-demo launcher accepts the same TCP, UDP, API and frontend port overrides. If the frontend port changes, pass the matching `-FrontendPort` to the firewall script so it opens only that browser port. The frontend launcher points its same-origin REST/SSE proxy at the selected local API port. The standalone `start-satellite.ps1` also accepts matching TCP, UDP and API overrides for protocol testing outside the browser demo. Default ports remain TCP `6000`, UDP `5001`, HTTP `8080`, and frontend TCP `8443`.

The standalone Java `SatelliteClient` entry point and `scripts/start-satellite.ps1` remain available for separate protocol testing. The four-laptop browser demonstration does not use those remote-client launchers. Browser identity selection does not register a satellite; only a Java client connection through the existing TCP registration protocol does.

The API port is selected with the `API_PORT` Java system property. Set `satellite.logs.dir` to write CSV files somewhere other than `logs/`.
