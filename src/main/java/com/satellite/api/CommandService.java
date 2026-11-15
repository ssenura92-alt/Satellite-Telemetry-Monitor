package com.satellite.api;

import com.satellite.server.CommandHandler;
import com.satellite.server.SatelliteManager;
import com.satellite.server.SatelliteStateService;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;

@Service
public class CommandService implements AutoCloseable {
    private static final long DEFAULT_ACK_TIMEOUT_MS = 5_000;
    private static final long LATE_ACK_RETENTION_MS = TimeUnit.MINUTES.toMillis(5);
    private final SatelliteStateService state;
    private final SatelliteManager manager;
    private final CommandHandler handler;
    private final Map<String, CompletableFuture<SatelliteStateService.CommandRecord>> pending = new ConcurrentHashMap<>();
    private final Map<String, PendingCommand> tracked = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private final ScheduledExecutorService timeoutScheduler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "Satellite-Command-Ack-Timeouts");
        thread.setDaemon(true);
        return thread;
    });
    private final long ackTimeoutMs;

    public CommandService(SatelliteManager manager, SatelliteStateService state) {
        this(manager, state, DEFAULT_ACK_TIMEOUT_MS);
    }

    public CommandService(SatelliteManager manager, SatelliteStateService state, long ackTimeoutMs) {
        if (ackTimeoutMs < 1) throw new IllegalArgumentException("ACK timeout must be positive");
        this.state = state;
        this.manager = manager;
        this.handler = new CommandHandler(manager, state);
        this.ackTimeoutMs = ackTimeoutMs;
    }

    public SatelliteStateService.CommandRecord send(String satelliteId, String command) {
        requireConnected(satelliteId);
        String id = UUID.randomUUID().toString();
        Socket connection = manager.getSatellite(satelliteId);
        Instant requestedAt = Instant.now();
        var record = new SatelliteStateService.CommandRecord(id, satelliteId, command,
                "PENDING", null, requestedAt, null, null);
        begin(record, null, connection);
        CommandHandler.DeliveryResult delivery = handler.deliverCommand(satelliteId, id, command, connection);
        if (!delivery.delivered()) {
            SatelliteStateService.CommandRecord failed = failDelivery(id, delivery.error());
            if (delivery.connectionLost()) disconnected(satelliteId, delivery.connection(), delivery.error());
            return failed;
        }
        return currentRecord(satelliteId, id, record);
    }

    public void acknowledged(String commandId, String satelliteId, String status) {
        acknowledged(commandId, satelliteId, status, null);
    }

    public void acknowledged(String commandId, String satelliteId, String status, String error) {
        if (commandId == null || commandId.isBlank()) return;
        synchronized (lifecycleLock) {
            SatelliteStateService.CommandRecord old = findCommand(commandId, satelliteId);
            if (old == null || (!"PENDING".equals(old.status()) && !"TIMEOUT".equals(old.status()))) return;
            PendingCommand metadata = tracked.get(commandId);
            if (metadata == null) return;
            CompletableFuture<SatelliteStateService.CommandRecord> completion = pending.remove(commandId);
            if ("PENDING".equals(old.status()) && completion == null) return;
            String commandStatus = "SUCCESS".equalsIgnoreCase(status) ? "ACKNOWLEDGED" : "FAILED";
            String commandError = "ACKNOWLEDGED".equals(commandStatus) ? null
                    : (error == null || error.isBlank() ? "Satellite rejected command: " + status : error);
            var result = new SatelliteStateService.CommandRecord(commandId, satelliteId, old.command(), commandStatus,
                    status, old.requestedAt(), Instant.now(), commandError);
            if ("ACKNOWLEDGED".equals(commandStatus)) applyAcknowledgedCommand(satelliteId, metadata);
            tracked.remove(commandId, metadata);
            if (completion != null) completion.complete(result);
            state.recordCommand(result);
        }
    }

    private void applyAcknowledgedCommand(String satelliteId, PendingCommand metadata) {
        switch (metadata.command()) {
            case "PAUSE" -> state.setTelemetryPaused(satelliteId, true);
            case "RESUME" -> state.setTelemetryPaused(satelliteId, false);
            case "RESTART" -> {
                state.setTelemetryPaused(satelliteId, false);
                var current = state.getSatelliteConfiguration(satelliteId);
                String mode = current == null ? "MANUAL" : current.telemetryMode();
                state.setSatelliteConfiguration(satelliteId, SatelliteStateService.SatelliteConfiguration.defaults(mode));
            }
            case "CONFIG_UPDATE" -> {
                if (metadata.configuration() != null && state.getSatellite(satelliteId) != null)
                    state.setSatelliteConfiguration(satelliteId, metadata.configuration());
            }
            default -> { }
        }
    }

    private void begin(SatelliteStateService.CommandRecord record,
            SatelliteStateService.SatelliteConfiguration configuration, Socket connection) {
        CompletableFuture<SatelliteStateService.CommandRecord> completion = new CompletableFuture<>();
        PendingCommand metadata = new PendingCommand(record.command().toUpperCase(java.util.Locale.ROOT), configuration, connection);
        synchronized (lifecycleLock) {
            pending.put(record.commandId(), completion);
            tracked.put(record.commandId(), metadata);
            state.recordCommand(record);
        }
        timeoutScheduler.schedule(() -> expire(record.commandId(), record, completion, metadata),
                ackTimeoutMs, TimeUnit.MILLISECONDS);
        timeoutScheduler.schedule(() -> tracked.remove(record.commandId(), metadata),
                Math.max(LATE_ACK_RETENTION_MS, ackTimeoutMs), TimeUnit.MILLISECONDS);
    }

    private void expire(String commandId, SatelliteStateService.CommandRecord requested,
            CompletableFuture<SatelliteStateService.CommandRecord> completion, PendingCommand metadata) {
        synchronized (lifecycleLock) {
            if (!pending.remove(commandId, completion)) return;
            SatelliteStateService.CommandRecord old = findCommand(commandId, requested.satelliteId());
            if (old == null || !"PENDING".equals(old.status())) return;
            var timeout = new SatelliteStateService.CommandRecord(commandId, requested.satelliteId(),
                    requested.command(), "TIMEOUT", null, requested.requestedAt(), Instant.now(), "ACK timeout");
            completion.complete(timeout);
            state.recordCommand(timeout);
        }
    }

    private SatelliteStateService.CommandRecord failDelivery(String commandId, String reason) {
        synchronized (lifecycleLock) {
            SatelliteStateService.CommandRecord old = state.getCommands(null).stream()
                    .filter(record -> record.commandId().equals(commandId)).findFirst().orElse(null);
            if (old == null || !"PENDING".equals(old.status())) return old;
            pending.remove(commandId);
            tracked.remove(commandId);
            var failed = new SatelliteStateService.CommandRecord(commandId, old.satelliteId(), old.command(),
                    "FAILED", "FAILED", old.requestedAt(), Instant.now(), reason);
            state.recordCommand(failed);
            return failed;
        }
    }

    private SatelliteStateService.CommandRecord findCommand(String commandId, String satelliteId) {
        return state.getCommands(satelliteId).stream()
                .filter(record -> record.commandId().equals(commandId)).findFirst().orElse(null);
    }

    private SatelliteStateService.CommandRecord currentRecord(String satelliteId, String commandId,
            SatelliteStateService.CommandRecord fallback) {
        SatelliteStateService.CommandRecord current = findCommand(commandId, satelliteId);
        return current == null ? fallback : current;
    }

    private void requireConnected(String satelliteId) {
        if (!state.getSatellites().stream().anyMatch(s -> s.id().equals(satelliteId) && s.connected()))
            throw new ApiException(409, "SATELLITE_DISCONNECTED", "Satellite is not connected");
    }

    public void legacyAcknowledged(String satelliteId, String status) {
        legacyAcknowledged(satelliteId, status, null);
    }

    public void legacyAcknowledged(String satelliteId, String status, String error) {
        var pendingCommands = state.getCommands(satelliteId).stream()
                .filter(c -> "PENDING".equals(c.status())).toList();
        if (pendingCommands.size() == 1) acknowledged(pendingCommands.getFirst().commandId(), satelliteId, status, error);
    }

    public SatelliteStateService.CommandRecord updateConfig(String satelliteId, SatelliteStateService.SatelliteConfiguration config) {
        requireConnected(satelliteId);
        String id = UUID.randomUUID().toString();
        Socket connection = manager.getSatellite(satelliteId);
        Instant requestedAt = Instant.now();
        var command = new SatelliteStateService.CommandRecord(id, satelliteId, "CONFIG_UPDATE", "PENDING", null, requestedAt, null, null);
        begin(command, config, connection);
        CommandHandler.DeliveryResult delivery = handler.deliverConfigUpdate(satelliteId, id, config, connection);
        if (!delivery.delivered()) {
            failDelivery(id, delivery.error());
            if (delivery.connectionLost()) disconnected(satelliteId, delivery.connection(), delivery.error());
            throw new ApiException(409, "SATELLITE_DISCONNECTED", delivery.error());
        }
        return currentRecord(satelliteId, id, command);
    }

    public SatelliteStateService.CommandRecord submitManualTelemetry(String satelliteId,
            double temperature, double battery, double altitude, double velocity, double signalStrength) {
        var satellite = state.getSatellite(satelliteId);
        if (satellite == null || !satellite.connected())
            throw new ApiException(409, "SATELLITE_DISCONNECTED", "Satellite is not connected");
        if (satellite.telemetryPaused())
            throw new ApiException(409, "TELEMETRY_PAUSED", "Satellite telemetry is paused; resume it before submitting a manual reading");
        if (!"MANUAL".equals(satellite.configuration().telemetryMode()))
            throw new ApiException(409, "SIMULATION_MODE_ACTIVE", "Switch the satellite to MANUAL mode before submitting telemetry");
        var telemetry = new SatelliteStateService.TelemetrySample(Instant.now(), satelliteId,
                temperature, battery, altitude, velocity, signalStrength);
        String id = UUID.randomUUID().toString();
        Socket connection = manager.getSatellite(satelliteId);
        Instant requestedAt = Instant.now();
        var command = new SatelliteStateService.CommandRecord(id, satelliteId, "MANUAL_TELEMETRY", "PENDING", null, requestedAt, null, null);
        begin(command, null, connection);
        CommandHandler.DeliveryResult delivery = handler.deliverManualTelemetry(satelliteId, id, telemetry, connection);
        if (!delivery.delivered()) {
            failDelivery(id, delivery.error());
            if (delivery.connectionLost()) disconnected(satelliteId, delivery.connection(), delivery.error());
            throw new ApiException(409, "SATELLITE_DISCONNECTED", delivery.error());
        }
        return currentRecord(satelliteId, id, command);
    }

    public void disconnected(String satelliteId) {
        disconnectPending(satelliteId, null, "Satellite disconnected before ACK", false);
    }

    public void disconnected(String satelliteId, Socket connection, String reason) {
        disconnectPending(satelliteId, connection, reason, true);
    }

    private void disconnectPending(String satelliteId, Socket connection, String reason, boolean matchConnection) {
        synchronized (lifecycleLock) {
            for (SatelliteStateService.CommandRecord record : state.getCommands(satelliteId)) {
                if (!"PENDING".equals(record.status())) continue;
                PendingCommand metadata = tracked.get(record.commandId());
                if (matchConnection && (metadata == null || metadata.connection() != connection)) continue;
                CompletableFuture<SatelliteStateService.CommandRecord> future = pending.remove(record.commandId());
                if (metadata != null) tracked.remove(record.commandId(), metadata);
                var failed = new SatelliteStateService.CommandRecord(record.commandId(), satelliteId, record.command(),
                        "FAILED", null, record.requestedAt(), Instant.now(), reason);
                if (future != null) future.complete(failed);
                if (metadata != null) state.recordCommand(failed);
            }
        }
    }

    @Override
    public void close() {
        timeoutScheduler.shutdownNow();
        synchronized (lifecycleLock) {
            pending.clear();
            tracked.clear();
        }
    }

    private record PendingCommand(String command, SatelliteStateService.SatelliteConfiguration configuration,
            Socket connection) { }
}
