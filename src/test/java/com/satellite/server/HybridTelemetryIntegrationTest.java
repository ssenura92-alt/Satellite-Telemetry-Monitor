package com.satellite.server;

import static org.junit.jupiter.api.Assertions.*;
import com.satellite.api.CommandService;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class HybridTelemetryIntegrationTest {
    @Test
    @Timeout(value = 35)
    void startsManualClientsOnDemandRetainsReadingsAndSwitchesModesWithoutDuplicateTasks() throws Exception {
        SatelliteStateService previousState = SatelliteManager.getDefaultStateService();
        String previousLogs = System.getProperty("satellite.logs.dir");
        Path logs = Files.createTempDirectory("hybrid-telemetry-test-");
        System.setProperty("satellite.logs.dir", logs.toString());
        SatelliteStateService state = new SatelliteStateService();
        SatelliteManager manager = new SatelliteManager(state);
        CommandService commands = new CommandService(manager, state);
        TelemetryProcessor.setStateService(state);
        AlertManager.setStateService(state);
        UDPReceiver receiver = new UDPReceiver(0);
        Thread udpThread = new Thread(receiver::run, "Hybrid-Test-UDP");
        ExecutorService handlers = Executors.newCachedThreadPool();
        SatelliteSimulationSupervisor supervisor = null;
        Thread acceptThread = null;

        try (ServerSocket tcpListener = new ServerSocket(0)) {
            udpThread.setDaemon(true);
            udpThread.start();
            assertTrue(receiver.awaitReady(3, TimeUnit.SECONDS));
            supervisor = new SatelliteSimulationSupervisor("127.0.0.1", tcpListener.getLocalPort(), receiver.boundPort(), manager);
            SatelliteSimulationSupervisor activeSupervisor = supervisor;
            acceptThread = new Thread(() -> {
                while (!tcpListener.isClosed()) {
                    try {
                        var socket = tcpListener.accept();
                        handlers.execute(new SatelliteHandler(socket, manager, state, commands));
                    } catch (java.io.IOException error) {
                        if (!tcpListener.isClosed()) throw new RuntimeException(error);
                        return;
                    }
                }
            }, "Hybrid-Test-TCP-Acceptor");
            acceptThread.setDaemon(true);
            acceptThread.start();

            assertEquals(0, state.registeredCount());
            activeSupervisor.startSatellite("SAT-01");
            await(() -> manager.isConnected("SAT-01"), Duration.ofSeconds(3));
            await(() -> state.getSatellite("SAT-01") != null
                    && state.getSatellite("SAT-01").lastHeartbeatAt() != null, Duration.ofSeconds(3));
            assertNull(state.getSatellite("SAT-01").latestTelemetry());
            assertEquals("MANUAL", state.getSatelliteConfiguration("SAT-01").telemetryMode());

            var manual = commands.submitManualTelemetry("SAT-01", 31.5, 68, 415, 7.3, 54);
            awaitCommand(state, manual.commandId(), "ACKNOWLEDGED");
            await(() -> {
                var latest = state.getSatellite("SAT-01").latestTelemetry();
                return latest != null && latest.temperature() == 31.5 && latest.battery() == 68
                        && latest.altitude() == 415 && latest.velocity() == 7.3 && latest.signalStrength() == 54;
            }, Duration.ofSeconds(3));
            var submittedReading = state.getSatellite("SAT-01").latestTelemetry();
            Instant heartbeatBeforeManualWait = state.getSatellite("SAT-01").lastHeartbeatAt();
            Thread.sleep(2500);
            assertEquals(1, state.getTelemetry("SAT-01", null, null, null, 20).size());
            assertEquals(submittedReading, state.getSatellite("SAT-01").latestTelemetry());
            assertTrue(state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(heartbeatBeforeManualWait));

            var simulation = new SatelliteStateService.SatelliteConfiguration(100, 250, 10, 30, 66, 52, "SIMULATION");
            var simulationCommand = commands.updateConfig("SAT-01", simulation);
            awaitCommand(state, simulationCommand.commandId(), "ACKNOWLEDGED");
            assertEquals(simulation, state.getSatelliteConfiguration("SAT-01"));
            await(() -> state.getTelemetry("SAT-01", null, null, null, 20).size() >= 3, Duration.ofSeconds(3));
            assertTrue(state.getTelemetry("SAT-01", null, null, null, 20).stream()
                    .map(SatelliteStateService.TelemetrySample::temperature).distinct().count() >= 2,
                    "Simulation mode should generate changing telemetry readings");

            var pauseSimulation = commands.send("SAT-01", "PAUSE");
            awaitCommand(state, pauseSimulation.commandId(), "ACKNOWLEDGED");
            assertTrue(state.getSatellite("SAT-01").telemetryPaused());
            int pausedSimulationCount = state.getTelemetry("SAT-01", null, null, null, 20).size();
            var pausedSimulationReading = state.getSatellite("SAT-01").latestTelemetry();
            Instant heartbeatAtPause = state.getSatellite("SAT-01").lastHeartbeatAt();
            var pausedSubmission = org.junit.jupiter.api.Assertions.assertThrows(com.satellite.api.ApiException.class,
                    () -> commands.submitManualTelemetry("SAT-01", 35, 66, 425, 7.2, 58));
            assertEquals("TELEMETRY_PAUSED", pausedSubmission.code());
            Thread.sleep(5300);
            assertEquals(pausedSimulationCount, state.getTelemetry("SAT-01", null, null, null, 20).size());
            assertEquals(pausedSimulationReading, state.getSatellite("SAT-01").latestTelemetry());
            assertTrue(state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(heartbeatAtPause));
            assertFalse(state.getSatellite("SAT-01").telemetryFresh());
            assertTrue(state.getSatellite("SAT-01").heartbeatFresh());
            assertTrue(state.getSatellite("SAT-01").connected());
            assertEquals("PAUSED", state.getSatellite("SAT-01").status());

            var resumeSimulation = commands.send("SAT-01", "RESUME");
            awaitCommand(state, resumeSimulation.commandId(), "ACKNOWLEDGED");
            assertFalse(state.getSatellite("SAT-01").telemetryPaused());
            await(() -> state.getTelemetry("SAT-01", null, null, null, 20).size() > pausedSimulationCount,
                    Duration.ofSeconds(3));

            var manualMode = new SatelliteStateService.SatelliteConfiguration(100, 250, 10, 30, 66, 52, "MANUAL");
            var manualModeCommand = commands.updateConfig("SAT-01", manualMode);
            awaitCommand(state, manualModeCommand.commandId(), "ACKNOWLEDGED");
            Thread.sleep(150);
            int stoppedTelemetryCount = state.getTelemetry("SAT-01", null, null, null, 20).size();
            var lastSimulationReading = state.getSatellite("SAT-01").latestTelemetry();
            Instant heartbeatBefore = state.getSatellite("SAT-01").lastHeartbeatAt();
            Thread.sleep(550);
            assertEquals(stoppedTelemetryCount, state.getTelemetry("SAT-01", null, null, null, 20).size());
            assertEquals(lastSimulationReading, state.getSatellite("SAT-01").latestTelemetry());
            assertTrue(state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(heartbeatBefore));

            var pauseManual = commands.send("SAT-01", "PAUSE");
            awaitCommand(state, pauseManual.commandId(), "ACKNOWLEDGED");
            int pausedManualCount = state.getTelemetry("SAT-01", null, null, null, 20).size();
            var pausedManualReading = state.getSatellite("SAT-01").latestTelemetry();
            Instant pausedManualHeartbeat = state.getSatellite("SAT-01").lastHeartbeatAt();
            var manualWhilePaused = org.junit.jupiter.api.Assertions.assertThrows(com.satellite.api.ApiException.class,
                    () -> commands.submitManualTelemetry("SAT-01", 41, 62, 440, 7.2, 65));
            assertEquals("TELEMETRY_PAUSED", manualWhilePaused.code());
            Thread.sleep(600);
            assertEquals(pausedManualCount, state.getTelemetry("SAT-01", null, null, null, 20).size());
            assertEquals(pausedManualReading, state.getSatellite("SAT-01").latestTelemetry());
            assertTrue(state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(pausedManualHeartbeat));
            var resumeManual = commands.send("SAT-01", "RESUME");
            awaitCommand(state, resumeManual.commandId(), "ACKNOWLEDGED");

            var secondManual = commands.submitManualTelemetry("SAT-01", 42, 61, 430, 7.1, 71);
            awaitCommand(state, secondManual.commandId(), "ACKNOWLEDGED");
            await(() -> {
                var latest = state.getSatellite("SAT-01").latestTelemetry();
                return latest != null && latest.temperature() == 42 && latest.battery() == 61;
            }, Duration.ofSeconds(3));

            var retainedReading = state.getSatellite("SAT-01").latestTelemetry();
            activeSupervisor.stopSatellite("SAT-01");
            await(() -> !state.getSatellite("SAT-01").connected(), Duration.ofSeconds(3));
            assertEquals("OFFLINE", state.getSatellite("SAT-01").status());
            assertEquals(retainedReading, state.getSatellite("SAT-01").latestTelemetry());
            activeSupervisor.startSatellite("SAT-01");
            await(() -> manager.isConnected("SAT-01") && state.getSatellite("SAT-01").lastHeartbeatAt().isAfter(retainedReading.timestamp()), Duration.ofSeconds(5));
            assertEquals(manualMode, state.getSatelliteConfiguration("SAT-01"));
            assertEquals(retainedReading.temperature(), state.getSatellite("SAT-01").latestTelemetry().temperature());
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
            if (previousLogs == null) System.clearProperty("satellite.logs.dir");
            else System.setProperty("satellite.logs.dir", previousLogs);
            try (var paths = Files.walk(logs)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    private static void awaitCommand(SatelliteStateService state, String commandId, String expected) throws Exception {
        await(() -> state.getCommands(null).stream().anyMatch(command -> command.commandId().equals(commandId)
                && expected.equals(command.status())), Duration.ofSeconds(5));
    }

    private static void await(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for hybrid telemetry state");
    }
}
