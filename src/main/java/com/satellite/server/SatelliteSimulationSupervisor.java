package com.satellite.server;

import com.satellite.client.SatelliteClient;
import com.satellite.client.SatelliteConfig;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class SatelliteSimulationSupervisor implements AutoCloseable {
    public static final List<String> SATELLITE_IDS = List.of("SAT-01", "SAT-02", "SAT-03");

    private final String groundStationHost;
    private final int tcpPort;
    private final int udpPort;
    private final SatelliteManager satelliteManager;
    private final SatelliteStateService stateService;
    private final Map<String, SatelliteClient> clients = new LinkedHashMap<>();
    private final Map<String, Long> clientStartedAtNanos = new LinkedHashMap<>();
    private final Set<String> desiredSatellites = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService recoveryScheduler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "Satellite-Simulation-Recovery");
        thread.setDaemon(true);
        return thread;
    });
    private boolean stopped;

    public SatelliteSimulationSupervisor(String groundStationHost, int tcpPort, int udpPort,
            SatelliteManager satelliteManager) {
        if (groundStationHost == null || groundStationHost.isBlank()) throw new IllegalArgumentException("Ground Station host is required");
        if (tcpPort < 1 || tcpPort > 65535 || udpPort < 1 || udpPort > 65535) throw new IllegalArgumentException("Ground Station ports must be between 1 and 65535");
        this.groundStationHost = groundStationHost;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
        this.satelliteManager = java.util.Objects.requireNonNull(satelliteManager);
        this.stateService = satelliteManager.getStateService();
        recoveryScheduler.scheduleWithFixedDelay(this::recoverUnhealthyClients, 1, 1, TimeUnit.SECONDS);
    }

    public synchronized void startSatellite(String satelliteId) {
        if (stopped) throw new IllegalStateException("Satellite simulation supervisor has stopped");
        if (!SATELLITE_IDS.contains(satelliteId)) throw new IllegalArgumentException("Unknown simulated satellite: " + satelliteId);
        desiredSatellites.add(satelliteId);
        try {
            startSatelliteInternal(satelliteId);
        } catch (RuntimeException error) {
            desiredSatellites.remove(satelliteId);
            throw error;
        }
    }

    private void startSatelliteInternal(String satelliteId) {
        SatelliteClient current = clients.get(satelliteId);
        if (current != null && current.isRunning() && satelliteManager.isRegistered(satelliteId)) return;
        if (current != null) {
            clients.remove(satelliteId, current);
            clientStartedAtNanos.remove(satelliteId);
            current.stop();
        }
        if (satelliteManager.isConnected(satelliteId))
            throw new IllegalStateException("Another satellite client is already connected as " + satelliteId);
        awaitRegistrationSlot(satelliteId);
        SatelliteConfig config = new SatelliteConfig(satelliteId, groundStationHost, tcpPort, udpPort);
        SatelliteClient client = SatelliteClient.forLocalSimulation(config);
        client.start();
        if (!client.isRunning()) {
            client.stop();
            throw new IllegalStateException("Could not start simulated satellite " + satelliteId);
        }
        try {
            awaitRegistered(satelliteId);
            client.startTransmissions();
            clients.put(satelliteId, client);
            clientStartedAtNanos.put(satelliteId, System.nanoTime());
        } catch (RuntimeException error) {
            client.stop();
            clientStartedAtNanos.remove(satelliteId);
            throw error;
        }
    }

    public synchronized void stopSatellite(String satelliteId) {
        if (!SATELLITE_IDS.contains(satelliteId)) throw new IllegalArgumentException("Unknown simulated satellite: " + satelliteId);
        desiredSatellites.remove(satelliteId);
        SatelliteClient client = clients.remove(satelliteId);
        clientStartedAtNanos.remove(satelliteId);
        stateService.setRecovering(satelliteId, false);
        if (client != null) {
            client.stop();
            awaitRegistrationSlot(satelliteId);
        }
    }

    private void recoverUnhealthyClients() {
        synchronized (this) {
            if (stopped) return;
            for (String satelliteId : List.copyOf(desiredSatellites)) {
                SatelliteClient client = clients.get(satelliteId);
                SatelliteStateService.SatelliteView satellite = stateService.getSatellite(satelliteId);
                if (satellite != null && satellite.recovering() && recoveryComplete(client, satellite)) {
                    stateService.setRecovering(satelliteId, false);
                    satellite = stateService.getSatellite(satelliteId);
                }
                if (client != null && client.isRunning() && satelliteManager.isRegistered(satelliteId)) {
                    boolean heartbeatNotReceived = satellite != null && satellite.connected()
                            && !satellite.heartbeatFresh();
                    if (!client.isHeartbeatTransmissionActive() || heartbeatNotReceived) {
                        String reason = heartbeatNotReceived
                                ? "Ground Station heartbeat reception is stale"
                                : "heartbeat scheduler task is inactive";
                        client.recoverHeartbeatTransmissionIfNeeded(reason, heartbeatNotReceived);
                    }
                }
                if (isPaused(client, satellite) || isHealthy(client, satelliteId, satellite)) continue;
                try {
                    System.err.println("[RECOVERY] Restarting unhealthy managed satellite " + satelliteId);
                    stateService.setRecovering(satelliteId, true);
                    clients.remove(satelliteId, client);
                    clientStartedAtNanos.remove(satelliteId);
                    if (client != null) client.stop();
                    else {
                        var registeredSocket = satelliteManager.getSatellite(satelliteId);
                        if (registeredSocket != null) registeredSocket.close();
                    }
                    awaitRegistrationSlot(satelliteId);
                    startSatelliteInternal(satelliteId);
                } catch (Exception error) {
                    System.err.println("[RECOVERY] Could not restart managed satellite " + satelliteId + ": " + error.getMessage());
                }
            }
        }
    }

    private static boolean isPaused(SatelliteClient client, SatelliteStateService.SatelliteView satellite) {
        return (client != null && client.isTelemetryPaused()) || (satellite != null && satellite.telemetryPaused());
    }

    private boolean isHealthy(SatelliteClient client, String satelliteId,
            SatelliteStateService.SatelliteView satellite) {
        if (client == null || !client.isRunning() || !satelliteManager.isRegistered(satelliteId) || satellite == null) return false;
        long startedAt = clientStartedAtNanos.getOrDefault(satelliteId, 0L);
        if (startedAt > 0 && System.nanoTime() - startedAt < TimeUnit.MILLISECONDS.toNanos(
                stateService.getConfiguration().offlineTimeoutMs())) return true;
        String mode = satellite == null || satellite.configuration() == null ? client.getTelemetryMode()
                : satellite.configuration().telemetryMode();
        if ("SIMULATION".equalsIgnoreCase(mode) && !client.isTelemetryTransmissionActive()) return false;
        return !"OFFLINE".equals(satellite.status());
    }

    private boolean recoveryComplete(SatelliteClient client, SatelliteStateService.SatelliteView satellite) {
        if (client == null || !client.isRunning() || !satellite.connected() || !satellite.heartbeatFresh()) return false;
        String mode = satellite.configuration() == null ? client.getTelemetryMode() : satellite.configuration().telemetryMode();
        return !"SIMULATION".equalsIgnoreCase(mode) || satellite.telemetryFresh();
    }

    private void awaitRegistrationSlot(String satelliteId) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (satelliteManager.getSatellite(satelliteId) != null && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for satellite registration to clear", error);
            }
        }
        if (satelliteManager.getSatellite(satelliteId) != null) {
            throw new IllegalStateException("Satellite registration is still active for " + satelliteId);
        }
    }

    private void awaitRegistered(String satelliteId) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!satelliteManager.isRegistered(satelliteId) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for satellite registration", error);
            }
        }
        if (!satelliteManager.isRegistered(satelliteId)) {
            throw new IllegalStateException("Ground Station did not register simulated satellite " + satelliteId);
        }
    }

    public synchronized boolean isRunning(String satelliteId) {
        SatelliteClient client = clients.get(satelliteId);
        return client != null && client.isRunning();
    }

    public synchronized List<String> getSatelliteIds() {
        return List.copyOf(clients.keySet());
    }

    @Override
    public synchronized void close() {
        if (stopped) return;
        stopped = true;
        desiredSatellites.clear();
        recoveryScheduler.shutdownNow();
        for (SatelliteClient client : clients.values()) client.stop();
        clients.clear();
        clientStartedAtNanos.clear();
    }
}
