package com.satellite.server;

import com.satellite.api.CommandService;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

class SatelliteSimulationHeartbeatIntegrationTest {
    @Test
    @Timeout(value = 90)
    void managedSatelliteKeepsHeartbeatCadenceAcrossModesConfigurationAndPauseResume() throws Exception {
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        String previousLogs = System.getProperty("satellite.logs.dir");
        Path logs = Files.createTempDirectory("managed-satellite-heartbeat-");
        System.setProperty("satellite.logs.dir", logs.toString());
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        TelemetryProcessor.setStateService(state);
        AlertManager.setStateService(state);
        UDPReceiver receiver = new UDPReceiver(0);
        Thread udpThread = new Thread(receiver::run, "Managed-Satellite-Heartbeat-UDP");
        ExecutorService handlers = Executors.newCachedThreadPool();
        Thread acceptThread = null;
        SatelliteSimulationSupervisor supervisor = null;
        AtomicReference<Throwable> acceptFailure = new AtomicReference<>();

        try (ServerSocket tcpListener = new ServerSocket(0)) {
            tcpListener.setSoTimeout(250);
            udpThread.setDaemon(true);
            udpThread.start();
            assertTrue(receiver.awaitReady(3, TimeUnit.SECONDS));
            acceptThread = new Thread(() -> {
                while (!tcpListener.isClosed()) {
                    try {
                        var socket = tcpListener.accept();
                        handlers.execute(new SatelliteHandler(socket, manager, state, commands));
                    } catch (SocketTimeoutException ignored) {
                    } catch (SocketException error) {
                        if (!tcpListener.isClosed()) acceptFailure.compareAndSet(null, error);
                        return;
                    } catch (java.io.IOException error) {
                        if (!tcpListener.isClosed()) acceptFailure.compareAndSet(null, error);
                        return;
                    }
                }
            }, "Managed-Satellite-Heartbeat-TCP");
            acceptThread.setDaemon(true);
            acceptThread.start();

            supervisor = new SatelliteSimulationSupervisor("127.0.0.1", tcpListener.getLocalPort(),
                    receiver.boundPort(), manager);
            assertTrue(supervisor.getSatelliteIds().isEmpty());
            supervisor.startSatellite("SAT-01");
            var registeredConnection = manager.getSatellite("SAT-01");
            await(() -> state.getSatellite("SAT-01") != null
                    && state.getSatellite("SAT-01").lastHeartbeatAt() != null, Duration.ofSeconds(4));
            assertEquals("MANUAL", state.getSatelliteConfiguration("SAT-01").telemetryMode());
            assertNull(state.getSatellite("SAT-01").latestTelemetry());
            assertHeartbeatCadence(state);

            configure(commands, state, "MANUAL");
            assertHeartbeatCadence(state);
            assertNull(state.getSatellite("SAT-01").latestTelemetry());

            configure(commands, state, "SIMULATION");
            await(() -> state.getSatellite("SAT-01").lastTelemetryAt() != null, Duration.ofSeconds(4));
            assertHeartbeatCadence(state);

            var pause = commands.send("SAT-01", "PAUSE");
            awaitCommand(state, pause.commandId());
            assertTrue(state.getSatellite("SAT-01").telemetryPaused());
            Thread.sleep(1_100);
            var pausedTelemetry = state.getSatellite("SAT-01").latestTelemetry();
            int pausedHistorySize = state.getTelemetry("SAT-01", null, null, null, 100).size();

            var pausedStatus = commands.send("SAT-01", "STATUS");
            awaitCommandStatus(state, pausedStatus.commandId(), "ACKNOWLEDGED");
            var pausedConfiguration = new SatelliteStateService.SatelliteConfiguration(1_000, 2_000, 20, 80, 72, 66, "SIMULATION");
            var configurationCommand = commands.updateConfig("SAT-01", pausedConfiguration);
            awaitCommandStatus(state, configurationCommand.commandId(), "ACKNOWLEDGED");
            await(() -> pausedConfiguration.equals(state.getSatelliteConfiguration("SAT-01")), Duration.ofSeconds(2));
            assertTrue(state.getSatellite("SAT-01").telemetryPaused());

            var invalidConfiguration = new SatelliteStateService.SatelliteConfiguration(0, 2_000, 20, 80, 72, 66, "SIMULATION");
            var failedConfiguration = commands.updateConfig("SAT-01", invalidConfiguration);
            awaitCommandStatus(state, failedConfiguration.commandId(), "FAILED");
            var failedRecord = state.getCommands("SAT-01").stream()
                    .filter(command -> command.commandId().equals(failedConfiguration.commandId())).findFirst().orElseThrow();
            assertTrue(failedRecord.error().contains("Invalid satellite configuration"));
            assertEquals(pausedConfiguration, state.getSatelliteConfiguration("SAT-01"));

            var statusAfterFailure = commands.send("SAT-01", "STATUS");
            awaitCommandStatus(state, statusAfterFailure.commandId(), "ACKNOWLEDGED");
            assertTrue(supervisor.isRunning("SAT-01"));
            assertTrue(manager.isConnected("SAT-01"));
            assertHeartbeatCadence(state);
            assertEquals(pausedTelemetry, state.getSatellite("SAT-01").latestTelemetry());
            assertEquals(pausedHistorySize, state.getTelemetry("SAT-01", null, null, null, 100).size());
            await(() -> !state.getSatellite("SAT-01").telemetryFresh(), Duration.ofSeconds(6));
            assertTrue(state.getSatellite("SAT-01").heartbeatFresh());
            assertEquals("PAUSED", state.getSatellite("SAT-01").status());
            assertFalse(state.getSatellite("SAT-01").telemetryFresh());
            assertHeartbeatContinuesWhilePaused(state, manager, registeredConnection, pausedTelemetry,
                    pausedHistorySize, Duration.ofSeconds(30));

            var resume = commands.send("SAT-01", "RESUME");
            awaitCommand(state, resume.commandId());
            assertFalse(state.getSatellite("SAT-01").telemetryPaused());
            Instant pausedAt = state.getSatellite("SAT-01").lastTelemetryAt();
            await(() -> state.getSatellite("SAT-01").lastTelemetryAt().isAfter(pausedAt), Duration.ofSeconds(4));
            assertHeartbeatCadence(state);

            var pauseAgain = commands.send("SAT-01", "PAUSE");
            awaitCommandStatus(state, pauseAgain.commandId(), "ACKNOWLEDGED");
            assertTrue(state.getSatellite("SAT-01").telemetryPaused());
            Instant beforeRestartTelemetry = state.getSatellite("SAT-01").lastTelemetryAt();
            var restart = commands.send("SAT-01", "RESTART");
            awaitCommandStatus(state, restart.commandId(), "ACKNOWLEDGED");
            assertFalse(state.getSatellite("SAT-01").telemetryPaused());
            assertEquals("SIMULATION", state.getSatelliteConfiguration("SAT-01").telemetryMode());
            await(() -> state.getSatellite("SAT-01").lastTelemetryAt().isAfter(beforeRestartTelemetry), Duration.ofSeconds(4));
            var statusAfterRestart = commands.send("SAT-01", "STATUS");
            awaitCommand(state, statusAfterRestart.commandId());
            assertSame(registeredConnection, manager.getSatellite("SAT-01"));
            assertHeartbeatCadence(state);

            configure(commands, state, "MANUAL");
            Thread.sleep(1_100);
            var manual = commands.submitManualTelemetry("SAT-01", 31.5, 68, 415, 7.3, 54);
            awaitCommand(state, manual.commandId());
            await(() -> state.getSatellite("SAT-01").latestTelemetry() != null
                    && state.getSatellite("SAT-01").latestTelemetry().temperature() == 31.5,
                    Duration.ofSeconds(3));
            var submittedReading = state.getSatellite("SAT-01").latestTelemetry();
            int manualHistorySize = state.getTelemetry("SAT-01", null, null, null, 100).size();
            assertHeartbeatCadence(state);
            assertEquals(submittedReading, state.getSatellite("SAT-01").latestTelemetry());
            assertEquals(manualHistorySize, state.getTelemetry("SAT-01", null, null, null, 100).size());
            assertTrue(state.getSatellite("SAT-01").connected());
            assertTrue(state.getSatellite("SAT-01").heartbeatFresh());
            assertNull(acceptFailure.get());
        } finally {
            if (supervisor != null) supervisor.close();
            manager.disconnectAll();
            receiver.stop();
            udpThread.join(1500);
            handlers.shutdownNow();
            handlers.awaitTermination(2, TimeUnit.SECONDS);
            if (acceptThread != null) acceptThread.join(1500);
            SatelliteActivityMonitor.stop();
            TelemetryProcessor.setStateService(previousState);
            AlertManager.setStateService(previousState);
            SatelliteManager.setDefaultStateService(previousState);
            SatelliteActivityMonitor.setStateService(previousState);
            if (previousLogs == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousLogs);
            try (var paths = Files.walk(logs)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (java.io.IOException ignored) { }
                });
            }
        }
    }

    private static void configure(CommandService commands, SatelliteStateService state, String mode) throws Exception {
        var configuration = new SatelliteStateService.SatelliteConfiguration(1_000, 2_000, 20, 80, 80, 75, mode);
        var command = commands.updateConfig("SAT-01", configuration);
        awaitCommand(state, command.commandId());
        await(() -> configuration.equals(state.getSatelliteConfiguration("SAT-01")), Duration.ofSeconds(2));
    }

    private static void assertHeartbeatCadence(SatelliteStateService state) throws Exception {
        Instant previous = state.getSatellite("SAT-01").lastHeartbeatAt();
        Instant first = awaitNextHeartbeat(state, previous);
        Instant second = awaitNextHeartbeat(state, first);
        long intervalMs = Duration.between(first, second).toMillis();
        assertTrue(intervalMs >= 1_000 && intervalMs <= 4_000,
                "Expected approximately 2-second heartbeat interval, got " + intervalMs + " ms");
    }

    private static Instant awaitNextHeartbeat(SatelliteStateService state, Instant previous) throws Exception {
        await(() -> state.getSatellite("SAT-01").lastHeartbeatAt() != null
                && state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(previous), Duration.ofSeconds(5));
        return state.getSatellite("SAT-01").lastHeartbeatAt();
    }

    private static void assertHeartbeatContinuesWhilePaused(SatelliteStateService state, SatelliteManager manager,
            java.net.Socket registeredConnection, SatelliteStateService.TelemetrySample pausedTelemetry,
            int pausedHistorySize, Duration duration) throws Exception {
        Instant firstHeartbeat = state.getSatellite("SAT-01").lastHeartbeatAt();
        Instant previousHeartbeat = firstHeartbeat;
        int heartbeatCount = 0;
        long deadline = System.nanoTime() + duration.toNanos();
        while (System.nanoTime() < deadline) {
            Instant previous = previousHeartbeat;
            await(() -> state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(previous), Duration.ofSeconds(4));
            Instant currentHeartbeat = state.getSatellite("SAT-01").lastHeartbeatAt();
            long intervalMs = Duration.between(previousHeartbeat, currentHeartbeat).toMillis();
            assertTrue(intervalMs >= 1_000 && intervalMs <= 4_000,
                    "Expected an independent approximately 2-second heartbeat while paused, got " + intervalMs + " ms");
            var current = state.getSatellite("SAT-01");
            assertEquals("PAUSED", current.status());
            assertTrue(current.heartbeatFresh());
            assertFalse(current.telemetryFresh());
            assertEquals(pausedTelemetry, current.latestTelemetry());
            assertEquals(pausedHistorySize, state.getTelemetry("SAT-01", null, null, null, 100).size());
            assertSame(registeredConnection, manager.getSatellite("SAT-01"));
            previousHeartbeat = currentHeartbeat;
            heartbeatCount++;
        }
        assertTrue(Duration.between(firstHeartbeat, previousHeartbeat).toSeconds() >= 28);
        assertTrue(heartbeatCount >= 14, "Expected at least 14 heartbeats during the 30-second paused interval");
    }

    private static void awaitCommand(SatelliteStateService state, String commandId) throws Exception {
        awaitCommandStatus(state, commandId, "ACKNOWLEDGED");
    }

    private static void awaitCommandStatus(SatelliteStateService state, String commandId, String status) throws Exception {
        await(() -> state.getCommands("SAT-01").stream().anyMatch(command ->
                command.commandId().equals(commandId) && status.equals(command.status())), Duration.ofSeconds(5));
    }

    private static void await(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(15);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for managed satellite state");
    }
}
